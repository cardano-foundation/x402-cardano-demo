package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"sync"

	x402 "github.com/x402-foundation/x402/go/v2"
)

// Go core rebuilds a failed PAYMENT-RESPONSE receipt without the facilitator's
// extra and, except for settlement_pending, without its transaction; the
// TypeScript core relays both. The frontend needs them to tell an expired or
// rejected payment (start a new one) from a mismatch, so this server records
// the facilitator's last settle response per request and restores both fields
// on the receipt. A Go/TS core parity gap, to be reported upstream.

type settleHolderKey struct{}

// settleHolder keeps the outcome of the request's last Settle call.
type settleHolder struct {
	mu   sync.Mutex
	last *x402.SettleResponse
}

func (h *settleHolder) set(result *x402.SettleResponse) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.last = result
}

func (h *settleHolder) get() *x402.SettleResponse {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.last
}

func withSettleHolder(ctx context.Context) (context.Context, *settleHolder) {
	holder := &settleHolder{}
	return context.WithValue(ctx, settleHolderKey{}, holder), holder
}

// recordingFacilitator records each Settle outcome in the request's holder.
type recordingFacilitator struct {
	x402.FacilitatorClient
}

func (r recordingFacilitator) Settle(ctx context.Context, payload, requirements []byte) (*x402.SettleResponse, error) {
	result, err := r.FacilitatorClient.Settle(ctx, payload, requirements)
	if holder, ok := ctx.Value(settleHolderKey{}).(*settleHolder); ok {
		if err != nil {
			holder.set(nil)
		} else {
			holder.set(result)
		}
	}
	return result, err
}

// receiptWriter restores transaction and extra on a failed receipt before the
// headers are sent.
type receiptWriter struct {
	http.ResponseWriter
	holder  *settleHolder
	written bool
}

func (w *receiptWriter) WriteHeader(status int) {
	if !w.written {
		w.written = true
		w.restoreReceipt()
	}
	w.ResponseWriter.WriteHeader(status)
}

func (w *receiptWriter) Write(b []byte) (int, error) {
	if !w.written {
		w.WriteHeader(http.StatusOK)
	}
	return w.ResponseWriter.Write(b)
}

func (w *receiptWriter) restoreReceipt() {
	facilitator := w.holder.get()
	header := w.Header().Get("PAYMENT-RESPONSE")
	if facilitator == nil || facilitator.Success || header == "" {
		return
	}
	raw, err := base64.StdEncoding.DecodeString(header)
	if err != nil {
		return
	}
	var receipt x402.SettleResponse
	if json.Unmarshal(raw, &receipt) != nil || receipt.Success || receipt.ErrorReason != facilitator.ErrorReason {
		return
	}
	if facilitator.Transaction != "" {
		receipt.Transaction = facilitator.Transaction
	}
	receipt.Extra = facilitator.Extra
	encoded, err := json.Marshal(receipt)
	if err != nil {
		return
	}
	w.Header().Set("PAYMENT-RESPONSE", base64.StdEncoding.EncodeToString(encoded))
}
