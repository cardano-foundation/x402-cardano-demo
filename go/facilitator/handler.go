package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"

	x402 "github.com/x402-foundation/x402/go/v2"
)

// core is the part of the SDK facilitator the HTTP layer uses.
type core interface {
	Verify(ctx context.Context, payload, requirements []byte) (*x402.VerifyResponse, error)
	Settle(ctx context.Context, payload, requirements []byte) (*x402.SettleResponse, error)
	GetSupported() x402.SupportedResponse
}

type health struct {
	Status                string `json:"status"`
	Network               string `json:"network"`
	ConfirmationTimeoutMs int    `json:"confirmationTimeoutMs"`
	AcceptMempool         bool   `json:"acceptMempool"`
}

func newHandler(f core, h health) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /verify", func(w http.ResponseWriter, r *http.Request) {
		payload, requirements, ok := readBody(w, r)
		if !ok {
			return
		}
		result, err := f.Verify(r.Context(), payload, requirements)
		var verifyErr *x402.VerifyError
		switch {
		case errors.As(err, &verifyErr):
			// Invalid payments are protocol responses (HTTP 200), not transport errors.
			writeJSON(w, http.StatusOK, x402.VerifyResponse{IsValid: false, InvalidReason: verifyErr.InvalidReason, InvalidMessage: verifyErr.InvalidMessage, Payer: verifyErr.Payer})
		case err != nil:
			internalError(w, "verify", err)
		default:
			writeJSON(w, http.StatusOK, result)
		}
	})
	mux.HandleFunc("POST /settle", func(w http.ResponseWriter, r *http.Request) {
		payload, requirements, ok := readBody(w, r)
		if !ok {
			return
		}
		result, err := f.Settle(r.Context(), payload, requirements)
		var settleErr *x402.SettleError
		switch {
		case errors.As(err, &settleErr):
			writeJSON(w, http.StatusOK, x402.SettleResponse{Success: false, ErrorReason: settleErr.ErrorReason, ErrorMessage: settleErr.ErrorMessage,
				Payer: settleErr.Payer, Transaction: settleErr.Transaction, Network: settleErr.Network})
		case err != nil:
			internalError(w, "settle", err)
		default:
			writeJSON(w, http.StatusOK, result)
		}
	})
	mux.HandleFunc("GET /supported", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, http.StatusOK, f.GetSupported()) })
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, http.StatusOK, h) })
	return mux
}

func readBody(w http.ResponseWriter, r *http.Request) (json.RawMessage, json.RawMessage, bool) {
	var body struct {
		PaymentPayload      json.RawMessage `json:"paymentPayload"`
		PaymentRequirements json.RawMessage `json:"paymentRequirements"`
	}
	missing := func(raw json.RawMessage) bool { return len(raw) == 0 || string(raw) == "null" }
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&body); err != nil || missing(body.PaymentPayload) || missing(body.PaymentRequirements) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Missing paymentPayload or paymentRequirements"})
		return nil, nil, false
	}
	return body.PaymentPayload, body.PaymentRequirements, true
}

func internalError(w http.ResponseWriter, action string, err error) {
	log.Printf("[%s] %v", action, err)
	writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "Facilitator request failed; see its log."})
}

func writeJSON(w http.ResponseWriter, status int, value interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}
