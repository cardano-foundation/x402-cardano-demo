package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	x402 "github.com/x402-foundation/x402/go/v2"
	"github.com/x402-foundation/x402/go/v2/mechanisms/cardano"
	cardanoclient "github.com/x402-foundation/x402/go/v2/mechanisms/cardano/exact/client"
	cardanosigners "github.com/x402-foundation/x402/go/v2/signers/cardano"
	"github.com/x402-foundation/x402/go/v2/types"
)

const (
	buyerPhrase = "test walk nut penalty hip pave soap entry language right filter choice"
	payTo       = "addr_test1qpdp327fu3hpm8ljwkvjy7lfqj80x469rukv8q83jegrxumkegy93sy8slex9xny7z7cj3hgdx0ly3elexy4pgd2m4hqflxyfj"
)

// fakeFacilitator scripts verify and settle outcomes.
type fakeFacilitator struct {
	mu sync.Mutex
	// verifyOnce rejects every verification after the first, as spent inputs would.
	verifyOnce bool
	verifies   int
	settles    []func(txHash string) (*x402.SettleResponse, error)
}

func (f *fakeFacilitator) GetSupported(context.Context) (x402.SupportedResponse, error) {
	return x402.SupportedResponse{Kinds: []types.SupportedKind{{
		X402Version: 2, Scheme: "exact", Network: network,
		Extra: map[string]interface{}{
			"assetTransferMethods": []interface{}{"default"},
			"areFeesSponsored":     false,
			"l1Confirmations":      map[string]interface{}{"minimum": float64(0), "maximum": float64(20)},
		},
	}}}, nil
}

func (f *fakeFacilitator) Verify(_ context.Context, payload, _ []byte) (*x402.VerifyResponse, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.verifies++
	if f.verifyOnce && f.verifies > 1 {
		return &x402.VerifyResponse{IsValid: false, InvalidReason: cardano.ErrInputNotAvailable}, nil
	}
	return &x402.VerifyResponse{IsValid: true, Payer: "addr_test1payer"}, nil
}

func (f *fakeFacilitator) Settle(_ context.Context, payload, _ []byte) (*x402.SettleResponse, error) {
	f.mu.Lock()
	next := func(txHash string) (*x402.SettleResponse, error) {
		return &x402.SettleResponse{Success: true, Transaction: txHash, Network: network, Extra: map[string]interface{}{"status": "confirmed"}}, nil
	}
	if len(f.settles) > 0 {
		next, f.settles = f.settles[0], f.settles[1:]
	}
	f.mu.Unlock()
	return next(payloadTxHash(payload))
}

func payloadTxHash(raw []byte) string {
	var payload types.PaymentPayload
	if json.Unmarshal(raw, &payload) != nil {
		return ""
	}
	transaction, _ := payload.Payload["transaction"].(string)
	tx, err := cardano.DecodeTransaction(transaction)
	if err != nil {
		return ""
	}
	return tx.TxHash
}

func pending(txHash string) (*x402.SettleResponse, error) {
	return &x402.SettleResponse{Success: false, ErrorReason: x402.ErrSettlementPending, Transaction: txHash, Network: network,
		Extra: map[string]interface{}{"status": "pending", "transactionId": txHash}}, nil
}

// wallet is an in-memory chain for the client signer.
type wallet struct{ address string }

func (w wallet) UtxosAt(context.Context, string) ([]cardanosigners.Utxo, error) {
	return []cardanosigners.Utxo{
		{TxHash: strings.Repeat("1", 64), Index: 0, Address: w.address, Coin: 3_000_000},
		{TxHash: strings.Repeat("2", 64), Index: 0, Address: w.address, Coin: 60_000_000},
	}, nil
}

func (wallet) ProtocolParameters(context.Context) (*cardanosigners.ProtocolParameters, error) {
	return &cardanosigners.ProtocolParameters{MinFeeA: 44, MinFeeB: 155381, CoinsPerUtxoByte: 4310}, nil
}

type harness struct {
	t      *testing.T
	server *httptest.Server
	fac    *fakeFacilitator
	client interface {
		CreatePaymentPayload(ctx context.Context, r types.PaymentRequirements, res *types.ResourceInfo, ext map[string]interface{}) (types.PaymentPayload, error)
	}
}

func newHarness(t *testing.T, fac *fakeFacilitator, masumi *masumiOptions) *harness {
	t.Helper()
	handler, err := newDemoApp(context.Background(), appOptions{facilitator: fac, payTo: payTo, paymentTimeout: 10 * time.Second, masumi: masumi})
	require.NoError(t, err)
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	w, err := cardanosigners.NewWalletFromMnemonic(buyerPhrase, network, 0)
	require.NoError(t, err)
	signer, err := cardanosigners.NewClientSigner(cardanosigners.ClientSignerConfig{Mnemonic: buyerPhrase, Network: network, Provider: wallet{w.Address()}})
	require.NoError(t, err)
	client := x402.Newx402Client().DisableSpendControls().Register("cardano:*", cardanoclient.NewExactCardanoScheme(signer))
	return &harness{t: t, server: server, fac: fac, client: client}
}

func (h *harness) get(path string, header string) *http.Response {
	h.t.Helper()
	req, err := http.NewRequest(http.MethodGet, h.server.URL+path, nil)
	require.NoError(h.t, err)
	if header != "" {
		req.Header.Set("PAYMENT-SIGNATURE", header)
	}
	resp, err := http.DefaultClient.Do(req)
	require.NoError(h.t, err)
	return resp
}

// quote returns the 402 offer for path.
func (h *harness) quote(path string) x402.PaymentRequired {
	h.t.Helper()
	resp := h.get(path, "")
	defer resp.Body.Close()
	require.Equal(h.t, http.StatusPaymentRequired, resp.StatusCode)
	raw, err := base64.StdEncoding.DecodeString(resp.Header.Get("PAYMENT-REQUIRED"))
	require.NoError(h.t, err)
	var required x402.PaymentRequired
	require.NoError(h.t, json.Unmarshal(raw, &required))
	return required
}

// sign builds a fresh, signed payment for path's offer.
func (h *harness) sign(path string) string {
	h.t.Helper()
	required := h.quote(path)
	payload, err := h.client.CreatePaymentPayload(context.Background(), required.Accepts[0], required.Resource, nil)
	require.NoError(h.t, err)
	raw, err := json.Marshal(payload)
	require.NoError(h.t, err)
	return base64.StdEncoding.EncodeToString(raw)
}

func receipt(t *testing.T, resp *http.Response) x402.SettleResponse {
	t.Helper()
	raw, err := base64.StdEncoding.DecodeString(resp.Header.Get("PAYMENT-RESPONSE"))
	require.NoError(t, err)
	var settled x402.SettleResponse
	require.NoError(t, json.Unmarshal(raw, &settled))
	return settled
}

func readJSON(t *testing.T, resp *http.Response) map[string]interface{} {
	t.Helper()
	defer resp.Body.Close()
	var body map[string]interface{}
	require.NoError(t, json.NewDecoder(resp.Body).Decode(&body))
	return body
}

func TestServerRoutes(t *testing.T) {
	h := newHarness(t, &fakeFacilitator{}, nil)

	health := readJSON(t, h.get("/health", ""))
	assert.Equal(t, map[string]interface{}{"status": "ok", "network": network}, health)

	config := readJSON(t, h.get("/demo/config", ""))
	assert.EqualValues(t, 1, config["l1Confirmations"])
	assert.Equal(t, map[string]interface{}{"l1Confirmations": map[string]interface{}{"minimum": float64(0), "maximum": float64(20)}}, config["facilitator"])
	assert.Len(t, config["methods"], 2)

	resp, err := http.Post(h.server.URL+"/demo/config", "application/json", strings.NewReader(`{"l1Confirmations":3}`))
	require.NoError(t, err)
	assert.EqualValues(t, 3, readJSON(t, resp)["l1Confirmations"])
	for _, bad := range []string{`{"l1Confirmations":21}`, `{"l1Confirmations":1.5}`, `{"l1Confirmations":1,"x":1}`, `nope`} {
		resp, err := http.Post(h.server.URL+"/demo/config", "application/json", strings.NewReader(bad))
		require.NoError(t, err)
		resp.Body.Close()
		assert.Equal(t, http.StatusBadRequest, resp.StatusCode, bad)
	}

	offer := h.quote("/api/message?confirmations=5&requestId=abc-1").Accepts[0]
	assert.Equal(t, 600, offer.MaxTimeoutSeconds)
	assert.Equal(t, "lovelace", offer.Asset)
	assert.Equal(t, "2000000", offer.Amount)
	assert.Equal(t, payTo, offer.PayTo)
	if method, set := offer.Extra["assetTransferMethod"]; set {
		assert.Equal(t, "default", method, "the frontend reads an absent method as default")
	}
	assert.Equal(t, false, offer.Extra["areFeesSponsored"])
	assert.EqualValues(t, 5, offer.Extra["confirmationPolicy"].(map[string]interface{})["l1Confirmations"])
	assert.Equal(t, cardano.USDMPreprodAsset, h.quote("/api/message-usdm").Accepts[0].Asset)

	leading := h.quote("/api/message?confirmations=010").Accepts[0]
	assert.EqualValues(t, 10, leading.Extra["confirmationPolicy"].(map[string]interface{})["l1Confirmations"], "decimal, as in TypeScript")

	for _, path := range []string{"/api/message?confirmations=99", "/api/message?requestId=bad!id", "/api/message?other=1", "/api/message?confirmations=1.0", "/api/message?requestId=abc;x"} {
		resp := h.get(path, "")
		resp.Body.Close()
		assert.Equal(t, http.StatusBadRequest, resp.StatusCode, path)
	}

	req, _ := http.NewRequest(http.MethodHead, h.server.URL+"/api/message", nil)
	resp, err = http.DefaultClient.Do(req)
	require.NoError(t, err)
	resp.Body.Close()
	assert.Equal(t, http.StatusMethodNotAllowed, resp.StatusCode)
	assert.Equal(t, "GET", resp.Header.Get("Allow"))
}

func TestCORSPreflight(t *testing.T) {
	h := newHarness(t, &fakeFacilitator{}, nil)
	for path, header := range map[string]string{"/api/message": "payment-signature", "/demo/config": "content-type"} {
		req, _ := http.NewRequest(http.MethodOptions, h.server.URL+path, nil)
		req.Header.Set("Origin", "http://localhost:5173")
		req.Header.Set("Access-Control-Request-Method", "GET")
		req.Header.Set("Access-Control-Request-Headers", header)
		resp, err := http.DefaultClient.Do(req)
		require.NoError(t, err)
		resp.Body.Close()
		assert.Equal(t, http.StatusNoContent, resp.StatusCode, path)
		assert.Equal(t, "http://localhost:5173", resp.Header.Get("Access-Control-Allow-Origin"))
		assert.Contains(t, strings.ToLower(resp.Header.Get("Access-Control-Allow-Headers")), header)
	}
	req, _ := http.NewRequest(http.MethodGet, h.server.URL+"/api/message", nil)
	req.Header.Set("Origin", "http://localhost:5173")
	resp, err := http.DefaultClient.Do(req)
	require.NoError(t, err)
	resp.Body.Close()
	assert.Contains(t, resp.Header.Get("Access-Control-Expose-Headers"), "PAYMENT-REQUIRED")
	assert.Equal(t, "no-store", resp.Header.Get("Cache-Control"))
}

// A resumed request reaches settle with its remembered verification and gets
// the same response body; it is never verified again (its inputs are spent).
func TestResumedRetryReusesVerification(t *testing.T) {
	fac := &fakeFacilitator{verifyOnce: true}
	fac.settles = append(fac.settles, pending, pending)
	h := newHarness(t, fac, nil)
	path := "/api/message?requestId=op-1"
	header := h.sign(path)

	resp := h.get(path, header)
	resp.Body.Close()
	assert.NotEqual(t, http.StatusOK, resp.StatusCode, "two pending settles leave the payment pending")
	assert.Equal(t, x402.ErrSettlementPending, receipt(t, resp).ErrorReason)

	resp = h.get(path, header)
	require.Equal(t, http.StatusOK, resp.StatusCode)
	first := readJSON(t, resp)
	assert.Contains(t, first["message"], "2 tADA")
	assert.Equal(t, "op-1", first["operationId"])

	resp = h.get(path, header)
	require.Equal(t, http.StatusOK, resp.StatusCode)
	assert.Equal(t, first, readJSON(t, resp), "the operation's body, including paidAt, is cached")
	assert.Equal(t, 1, fac.verifies)
}

func TestTransactionReuseRefused(t *testing.T) {
	h := newHarness(t, &fakeFacilitator{}, nil)
	header := h.sign("/api/message?requestId=op-a")
	resp := h.get("/api/message?requestId=op-a", header)
	resp.Body.Close()
	require.Equal(t, http.StatusOK, resp.StatusCode)

	resp = h.get("/api/message?requestId=op-b", header)
	resp.Body.Close()
	assert.Equal(t, http.StatusPaymentRequired, resp.StatusCode)
	assert.Equal(t, "duplicate_payment_operation", rejection(t, resp))
}

func TestUndecodablePaymentAborts(t *testing.T) {
	h := newHarness(t, &fakeFacilitator{}, nil)
	required := h.quote("/api/message")
	payload := types.PaymentPayload{X402Version: 2, Accepted: required.Accepts[0], Resource: required.Resource,
		Payload: map[string]interface{}{"transaction": "bm90IGEgdHg=", "nonce": strings.Repeat("ab", 32) + "#0"}}
	raw, err := json.Marshal(payload)
	require.NoError(t, err)
	resp := h.get("/api/message", base64.StdEncoding.EncodeToString(raw))
	resp.Body.Close()
	assert.Equal(t, http.StatusPaymentRequired, resp.StatusCode)
	assert.Equal(t, "invalid_payment_operation", rejection(t, resp))
}

// Failed receipts keep the facilitator's transaction and extra, which the
// frontend needs to release an expired or rejected payment.
func TestFailureReceiptKeepsTransactionAndExtra(t *testing.T) {
	for name, outcome := range map[string]func(string) (*x402.SettleResponse, error){
		"expired": func(tx string) (*x402.SettleResponse, error) {
			return &x402.SettleResponse{Success: false, ErrorReason: cardano.ErrSettlementFailed, Transaction: tx, Network: network,
				Extra: map[string]interface{}{"status": "expired"}}, nil
		},
		"rejected": func(tx string) (*x402.SettleResponse, error) {
			return &x402.SettleResponse{Success: false, ErrorReason: cardano.ErrSettlementDefinitivelyRejected, Transaction: tx, Network: network,
				Extra: map[string]interface{}{"status": "rejected"}}, nil
		},
	} {
		t.Run(name, func(t *testing.T) {
			fac := &fakeFacilitator{settles: []func(string) (*x402.SettleResponse, error){outcome}}
			h := newHarness(t, fac, nil)
			header := h.sign("/api/message")
			resp := h.get("/api/message", header)
			resp.Body.Close()
			got := receipt(t, resp)
			want, _ := outcome(payloadTxHash(mustDecode(t, header)))
			assert.False(t, got.Success)
			assert.Equal(t, want.ErrorReason, got.ErrorReason)
			assert.Equal(t, want.Transaction, got.Transaction)
			assert.Equal(t, name, got.Extra["status"])
		})
	}
	t.Run("pending then error", func(t *testing.T) {
		fac := &fakeFacilitator{settles: []func(string) (*x402.SettleResponse, error){pending, func(string) (*x402.SettleResponse, error) {
			return nil, errors.New("facilitator returned 500")
		}}}
		h := newHarness(t, fac, nil)
		resp := h.get("/api/message", h.sign("/api/message"))
		resp.Body.Close()
		got := receipt(t, resp)
		assert.False(t, got.Success)
		assert.Nil(t, got.Extra, "an error never yields a terminal receipt")
	})
}

// rejection is the reason the frontend shows: PAYMENT-REQUIRED's error.
func rejection(t *testing.T, resp *http.Response) string {
	t.Helper()
	raw, err := base64.StdEncoding.DecodeString(resp.Header.Get("PAYMENT-REQUIRED"))
	require.NoError(t, err)
	var required x402.PaymentRequired
	require.NoError(t, json.Unmarshal(raw, &required))
	return required.Error
}

func mustDecode(t *testing.T, header string) []byte {
	t.Helper()
	raw, err := base64.StdEncoding.DecodeString(header)
	require.NoError(t, err)
	return raw
}

func TestMasumiForwarding(t *testing.T) {
	var seen struct {
		sync.Mutex
		signature, body string
	}
	agent := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/demo/config":
			_, _ = io.WriteString(w, `{"offers":[]}`)
		case "/x402/start_job":
			body, _ := io.ReadAll(r.Body)
			seen.Lock()
			seen.signature, seen.body = r.Header.Get("PAYMENT-SIGNATURE"), string(body)
			seen.Unlock()
			w.Header().Set("PAYMENT-REQUIRED", "offer")
			w.WriteHeader(http.StatusPaymentRequired)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(agent.Close)
	h := newHarness(t, &fakeFacilitator{}, &masumiOptions{agentURL: agent.URL})

	config := readJSON(t, h.get("/masumi/config", ""))
	assert.Equal(t, map[string]interface{}{"enabled": false}, config["sokosumi"])

	req, _ := http.NewRequest(http.MethodPost, h.server.URL+"/masumi/x402/start_job", strings.NewReader(`{"input":"hi"}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("PAYMENT-SIGNATURE", "sig")
	resp, err := http.DefaultClient.Do(req)
	require.NoError(t, err)
	resp.Body.Close()
	assert.Equal(t, http.StatusPaymentRequired, resp.StatusCode)
	assert.Equal(t, "offer", resp.Header.Get("PAYMENT-REQUIRED"))
	seen.Lock()
	assert.Equal(t, "sig", seen.signature)
	assert.Equal(t, `{"input":"hi"}`, seen.body)
	seen.Unlock()

	resp, err = http.Post(h.server.URL+"/masumi/x402/start_job", "text/plain", strings.NewReader("x"))
	require.NoError(t, err)
	resp.Body.Close()
	assert.Equal(t, http.StatusUnsupportedMediaType, resp.StatusCode)

	resp = h.get("/masumi/jobs/by-tx/nothex", "")
	resp.Body.Close()
	assert.Equal(t, http.StatusBadRequest, resp.StatusCode)
}
