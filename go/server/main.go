// Command server is the Go twin of the demo's resource server
// (server/src/server.ts and app.ts), built on the Go x402 SDK.
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	x402http "github.com/x402-foundation/x402/go/v2/http"

	"github.com/cardano-foundation/x402-cardano-demo/go/internal/dotenv"
)

func main() {
	if err := dotenv.Load("server/.env"); err != nil {
		log.Fatalf("Cannot read server/.env: %v", err)
	}
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	facilitatorURL := strings.TrimSpace(os.Getenv("FACILITATOR_URL"))
	if facilitatorURL == "" {
		facilitatorURL = "http://localhost:4022"
	}
	if err := httpURL(facilitatorURL); err != nil {
		return fmt.Errorf("FACILITATOR_URL %w", err)
	}
	payTo := strings.TrimSpace(os.Getenv("SERVER_CARDANO_ADDRESS"))
	if !strings.HasPrefix(payTo, "addr_test1") {
		return fmt.Errorf("set SERVER_CARDANO_ADDRESS to your preprod receiving address in server/.env")
	}
	waitMs := waitForFacilitator(facilitatorURL)

	clientTimeout := time.Duration(max(120_000, waitMs+45_000)) * time.Millisecond
	if raw := strings.TrimSpace(os.Getenv("FACILITATOR_TIMEOUT_MS")); raw != "" {
		ms, err := strconv.Atoi(raw)
		if err != nil || ms < waitMs+15_000 {
			return fmt.Errorf("FACILITATOR_TIMEOUT_MS must exceed the facilitator's confirmation wait by at least 15000ms")
		}
		clientTimeout = time.Duration(ms) * time.Millisecond
	}
	// One request may verify and settle twice (core retries a pending settle).
	paymentTimeout := 3*clientTimeout + 30*time.Second

	var l1Confirmations *int
	if raw := strings.TrimSpace(os.Getenv("L1_CONFIRMATIONS")); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil {
			return fmt.Errorf("L1_CONFIRMATIONS must be an integer")
		}
		l1Confirmations = &n
	}
	masumi, err := masumiFromEnv()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	handler, err := newDemoApp(ctx, appOptions{
		facilitator:     x402http.NewHTTPFacilitatorClient(&x402http.FacilitatorConfig{URL: facilitatorURL, Timeout: clientTimeout}),
		payTo:           payTo,
		l1Confirmations: l1Confirmations,
		usdmAsset:       strings.TrimSpace(os.Getenv("USDM_ASSET")),
		paymentTimeout:  paymentTimeout,
		masumi:          masumi,
	})
	if err != nil {
		return err
	}
	port := os.Getenv("PORT")
	if port == "" {
		port = "4021"
	}
	log.Printf("Resource server (Go): http://localhost:%s (facilitator timeout %s, payment timeout %s)", port, clientTimeout, paymentTimeout)
	return http.ListenAndServe("127.0.0.1:"+port, handler)
}

// waitForFacilitator waits briefly for /supported, then reads the confirmation
// wait /health advertises (75s when unavailable).
func waitForFacilitator(base string) int {
	client := &http.Client{Timeout: 2 * time.Second}
	for attempt := 0; ; attempt++ {
		response, err := client.Get(base + "/supported")
		if err == nil {
			response.Body.Close()
			if response.StatusCode == http.StatusOK {
				break
			}
		}
		if attempt == 19 {
			log.Fatalf("Cannot reach the Cardano facilitator at %s.", base)
		}
		time.Sleep(500 * time.Millisecond)
	}
	waitMs := 75_000
	if response, err := client.Get(base + "/health"); err == nil {
		defer response.Body.Close()
		var health struct {
			ConfirmationTimeoutMs int `json:"confirmationTimeoutMs"`
		}
		if response.StatusCode == http.StatusOK && json.NewDecoder(response.Body).Decode(&health) == nil && health.ConfirmationTimeoutMs > 0 {
			waitMs = health.ConfirmationTimeoutMs
		}
	}
	return waitMs
}

func masumiFromEnv() (*masumiOptions, error) {
	agentURL := strings.TrimSpace(os.Getenv("MASUMI_AGENT_URL"))
	if agentURL == "" {
		agentURL = "http://127.0.0.1:8787"
	}
	if err := httpURL(agentURL); err != nil {
		return nil, fmt.Errorf("MASUMI_AGENT_URL %w", err)
	}
	if strings.TrimSpace(os.Getenv("SOKOSUMI_API_KEY")) != "" {
		log.Print("SOKOSUMI_* is set but the Go server does not port the Sokosumi proxy; the Masumi tab offers x402 only.")
	}
	return &masumiOptions{agentURL: strings.TrimRight(agentURL, "/")}, nil
}

func httpURL(raw string) error {
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
		return fmt.Errorf("must be an http(s) URL, like http://127.0.0.1:8787")
	}
	return nil
}
