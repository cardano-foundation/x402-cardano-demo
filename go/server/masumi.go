package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"regexp"
	"time"
)

// Ports the agent forwarding of server/src/masumi.ts: the Masumi tab's calls
// go to the agent (masumi/: npm run agent) on fixed paths only, carrying just
// the JSON body and the x402 payment header. The Sokosumi credit proxy is not
// ported; /config reports it disabled.

type masumiOptions struct {
	agentURL string
	getTimeout,
	payTimeout time.Duration
}

var relayedHeaders = []string{"Content-Type", "PAYMENT-REQUIRED", "PAYMENT-RESPONSE"}

var txHashPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

func agentRouter(options masumiOptions) http.Handler {
	if options.getTimeout == 0 {
		options.getTimeout = 15 * time.Second
	}
	if options.payTimeout == 0 {
		// A paid request returns only after the facilitator has settled.
		options.payTimeout = 300 * time.Second
	}
	client := &http.Client{}
	forward := func(w http.ResponseWriter, r *http.Request, path, method string, body []byte, signature string) *http.Response {
		timeout := options.getTimeout
		if signature != "" {
			timeout = options.payTimeout
		}
		ctx, cancel := context.WithTimeout(r.Context(), timeout)
		request, err := http.NewRequestWithContext(ctx, method, options.agentURL+path, bytes.NewReader(body))
		if err != nil {
			cancel()
			writeJSON(w, http.StatusBadGateway, map[string]string{"error": "The Masumi agent sent an unreadable answer."})
			return nil
		}
		if body != nil {
			request.Header.Set("Content-Type", "application/json")
		}
		if signature != "" {
			request.Header.Set("PAYMENT-SIGNATURE", signature)
		}
		response, err := client.Do(request)
		if err != nil {
			cancel()
			if errors.Is(err, context.DeadlineExceeded) {
				message := "The agent did not answer in time."
				if signature != "" {
					// The payment may already be on chain: say where to look, never retry.
					message = "The agent did not answer the paid request in time. The payment may still settle; follow it at /masumi/jobs/by-tx/<lock tx hash>."
				}
				writeJSON(w, http.StatusGatewayTimeout, map[string]string{"error": message})
			} else {
				writeJSON(w, http.StatusBadGateway, map[string]string{"error": fmt.Sprintf("The Masumi agent is not reachable at %s. Start it with npm run agent in masumi/.", options.agentURL)})
			}
			return nil
		}
		response.Body = cancelOnClose{response.Body, cancel}
		return response
	}
	relay := func(w http.ResponseWriter, response *http.Response) {
		defer response.Body.Close()
		// Read the body first: it can still fail after the headers arrived.
		body, err := io.ReadAll(response.Body)
		if err != nil {
			writeJSON(w, http.StatusBadGateway, map[string]string{"error": "The Masumi agent sent an unreadable answer."})
			return
		}
		for _, name := range relayedHeaders {
			if value := response.Header.Get(name); value != "" {
				w.Header().Set(name, value)
			}
		}
		w.WriteHeader(response.StatusCode)
		_, _ = w.Write(body)
	}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /availability", func(w http.ResponseWriter, r *http.Request) {
		if response := forward(w, r, "/availability", http.MethodGet, nil, ""); response != nil {
			relay(w, response)
		}
	})
	// The agent's offers, with Sokosumi availability decided by this server.
	mux.HandleFunc("GET /config", func(w http.ResponseWriter, r *http.Request) {
		response := forward(w, r, "/demo/config", http.MethodGet, nil, "")
		if response == nil {
			return
		}
		if response.StatusCode < 200 || response.StatusCode > 299 {
			relay(w, response)
			return
		}
		defer response.Body.Close()
		var config map[string]interface{}
		if err := json.NewDecoder(response.Body).Decode(&config); err != nil || config == nil {
			writeJSON(w, http.StatusBadGateway, map[string]string{"error": "The Masumi agent sent an unreadable answer."})
			return
		}
		config["sokosumi"] = map[string]bool{"enabled": false}
		writeJSON(w, http.StatusOK, config)
	})
	for _, path := range []string{"/x402/start_job", "/x402/start_job/ada"} {
		mux.HandleFunc("POST "+path, func(w http.ResponseWriter, r *http.Request) {
			if mediaType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type")); err != nil || mediaType != "application/json" {
				writeJSON(w, http.StatusUnsupportedMediaType, map[string]string{"error": "Send application/json."})
				return
			}
			body, err := io.ReadAll(io.LimitReader(r.Body, 16<<10))
			if err != nil || !json.Valid(body) {
				writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Send a JSON body."})
				return
			}
			if response := forward(w, r, path, http.MethodPost, body, r.Header.Get("PAYMENT-SIGNATURE")); response != nil {
				relay(w, response)
			}
		})
	}
	mux.HandleFunc("GET /jobs/by-tx/{hash}", func(w http.ResponseWriter, r *http.Request) {
		hash := r.PathValue("hash")
		if !txHashPattern.MatchString(hash) {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid transaction hash"})
			return
		}
		if response := forward(w, r, "/jobs/by-tx/"+hash, http.MethodGet, nil, ""); response != nil {
			relay(w, response)
		}
	})
	return mux
}

type cancelOnClose struct {
	io.ReadCloser
	cancel context.CancelFunc
}

func (c cancelOnClose) Close() error {
	defer c.cancel()
	return c.ReadCloser.Close()
}
