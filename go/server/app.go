package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"sync"
	"time"

	x402 "github.com/x402-foundation/x402/go/v2"
	x402http "github.com/x402-foundation/x402/go/v2/http"
	nethttpmw "github.com/x402-foundation/x402/go/v2/http/nethttp"
	"github.com/x402-foundation/x402/go/v2/mechanisms/cardano"
	cardanoserver "github.com/x402-foundation/x402/go/v2/mechanisms/cardano/exact/server"
	"github.com/x402-foundation/x402/go/v2/types"
)

// Ports server/src/app.ts: the paid demo message in ADA and tUSDM, the
// confirmation controls, and the Masumi tab's forwarding.

const network = "cardano:preprod"

type appOptions struct {
	facilitator x402.FacilitatorClient
	payTo       string
	// l1Confirmations is the initial level; nil picks 1 clamped into range.
	l1Confirmations *int
	usdmAsset       string
	// paymentTimeout bounds verify plus up to two settle calls per request.
	paymentTimeout time.Duration
	masumi         *masumiOptions
}

type demoMethod struct {
	ID     string `json:"id"`
	Path   string `json:"path"`
	Label  string `json:"label"`
	Price  string `json:"price"`
	Asset  string `json:"asset"`
	Amount string `json:"amount"`
}

type confirmationRange struct {
	Minimum int `json:"minimum"`
	Maximum int `json:"maximum"`
}

var requestIDPattern = regexp.MustCompile(`^[a-zA-Z0-9-]{1,100}$`)
var levelPattern = regexp.MustCompile(`^-?\d+$`)

type operationKey struct{}

// operation identifies the request a payment pays for: method, path and the
// client's requestId (the transaction hash stands in when absent).
type operation struct {
	method, path, requestID string
}

func (o operation) id(txHash string) string {
	id := o.requestID
	if id == "" {
		id = txHash
	}
	return o.method + " " + o.path + ":" + id
}

type demoApp struct {
	options  appOptions
	server   *x402.X402ResourceServer
	payments *paymentOperations
	methods  []demoMethod
	rng      confirmationRange

	mu              sync.Mutex
	l1Confirmations int
	middleware      map[int]func(http.Handler) http.Handler
}

// newDemoApp configures the seller without starting a listener.
func newDemoApp(ctx context.Context, options appOptions) (http.Handler, error) {
	supported, err := options.facilitator.GetSupported(ctx)
	if err != nil {
		return nil, fmt.Errorf("cannot read the facilitator's supported kinds: %w", err)
	}
	var kind *types.SupportedKind
	for i := range supported.Kinds {
		k := supported.Kinds[i]
		if k.X402Version == 2 && k.Scheme == "exact" && string(k.Network) == network {
			kind = &k
			break
		}
	}
	if kind == nil {
		return nil, errors.New("the facilitator must support exact on cardano:preprod")
	}
	rng := confirmationRange{Minimum: 1, Maximum: 1}
	if raw, ok := kind.Extra["l1Confirmations"].(map[string]interface{}); ok {
		minimum, minOK := cardano.IntegerValue(raw["minimum"])
		maximum, maxOK := cardano.IntegerValue(raw["maximum"])
		if !minOK || !maxOK {
			return nil, errors.New("the facilitator returned an invalid confirmation range")
		}
		rng = confirmationRange{Minimum: int(minimum), Maximum: int(maximum)}
	}
	if rng.Minimum < -1 || rng.Maximum > 20 || rng.Minimum > rng.Maximum {
		return nil, errors.New("the facilitator returned an invalid confirmation range")
	}
	if !supportsDefault(kind.Extra["assetTransferMethods"]) {
		return nil, errors.New("the facilitator must support ordinary Cardano payments")
	}
	app := &demoApp{options: options, payments: newPaymentOperations(), rng: rng, middleware: map[int]func(http.Handler) http.Handler{}}
	app.l1Confirmations = min(max(1, rng.Minimum), rng.Maximum)
	if options.l1Confirmations != nil {
		app.l1Confirmations = *options.l1Confirmations
	}
	if !app.acceptsLevel(app.l1Confirmations) {
		return nil, fmt.Errorf("L1_CONFIRMATIONS must be in the facilitator's range %d..%d", rng.Minimum, rng.Maximum)
	}
	token := options.usdmAsset
	if token == "" {
		token = cardano.USDMPreprodAsset
	}
	app.methods = []demoMethod{
		{ID: "default", Path: "/api/message", Label: "ADA payment", Price: "2 tADA", Asset: "lovelace", Amount: "2000000"},
		{ID: "usdm", Path: "/api/message-usdm", Label: "Native token", Price: "0.10 tUSDM", Asset: token, Amount: "100000"},
	}

	app.server = x402.Newx402ResourceServer(x402.WithFacilitatorClient(recordingFacilitator{options.facilitator}))
	app.server.Register(network, cardanoserver.NewExactCardanoScheme())
	app.server.OnBeforeVerify(app.beforeVerify)
	app.server.OnAfterVerify(app.afterVerify)
	app.server.OnVerifyFailure(func(c x402.VerifyFailureContext) (*x402.VerifyFailureHookResult, error) {
		log.Printf("[verify] %v", c.Error)
		return nil, nil
	})
	app.server.OnSettleFailure(func(c x402.SettleFailureContext) (*x402.SettleFailureHookResult, error) {
		var settleErr *x402.SettleError
		if !errors.As(c.Error, &settleErr) || settleErr.ErrorReason != x402.ErrSettlementPending {
			log.Printf("[settle] %v", c.Error)
		}
		return nil, nil
	})
	if err := app.server.Initialize(ctx); err != nil {
		return nil, err
	}
	app.forLevel(app.l1Confirmations)
	return app.routes(), nil
}

func supportsDefault(raw interface{}) bool {
	switch methods := raw.(type) {
	case nil:
		return true
	case []interface{}:
		for _, m := range methods {
			if m == cardano.AssetTransferMethodDefault {
				return true
			}
		}
	case []string:
		for _, m := range methods {
			if m == cardano.AssetTransferMethodDefault {
				return true
			}
		}
	}
	return false
}

func (a *demoApp) acceptsLevel(n int) bool { return n >= a.rng.Minimum && n <= a.rng.Maximum }

// paymentIdentity is the transaction, operation and fingerprint of a payment
// under verification.
func paymentIdentity(c x402.VerifyContext) (*cardano.DecodedTransaction, string, string, error) {
	op, ok := c.Ctx.Value(operationKey{}).(operation)
	if !ok {
		return nil, "", "", errors.New("request has no operation")
	}
	transaction, _ := c.Payload.GetPayload()["transaction"].(string)
	tx, err := cardano.DecodeTransaction(transaction)
	if err != nil {
		return nil, "", "", err
	}
	// Bind a cached verification to the payload (with its signed transaction)
	// and requirements, not merely the transaction hash; changed terms are
	// verified afresh.
	sum := sha256.Sum256(append(append([]byte{}, c.PayloadBytes...), c.RequirementsBytes...))
	return tx, op.id(tx.TxHash), hex.EncodeToString(sum[:]), nil
}

// beforeVerify lets a resumed request reach settle, which owns post-broadcast
// checks, confirmation polling and expiry; fresh verification would reject the
// payment for spending its own inputs or passing its original TTL.
func (a *demoApp) beforeVerify(c x402.VerifyContext) (*x402.BeforeHookResult, error) {
	tx, op, fingerprint, err := paymentIdentity(c)
	if err != nil {
		return nil, nil // the official verifier explains malformed fresh payments
	}
	if result := a.payments.verified(tx.TxHash, op, fingerprint); result != nil {
		return &x402.BeforeHookResult{Skip: true, SkipVerifyResult: result}, nil
	}
	return nil, nil
}

// afterVerify binds a verified payment to its operation. Core ignores hook
// errors, so every failure aborts explicitly.
func (a *demoApp) afterVerify(c x402.VerifyResultContext) (*x402.AfterVerifyResult, error) {
	abort := func(reason string) (*x402.AfterVerifyResult, error) {
		return &x402.AfterVerifyResult{Abort: true, Reason: reason}, nil
	}
	if c.Result == nil || !c.Result.IsValid {
		return nil, nil
	}
	tx, op, fingerprint, err := paymentIdentity(c.VerifyContext)
	if err != nil {
		return abort("invalid_payment_operation")
	}
	validUntil := time.Time{}
	if tx.TTLSlot != nil {
		ms, err := cardano.SlotToPosixMs(network, *tx.TTLSlot)
		if err != nil {
			return abort("invalid_payment_operation")
		}
		validUntil = time.UnixMilli(ms)
	}
	if reason := a.payments.claim(tx.TxHash, op, validUntil); reason != "" {
		return abort(reason)
	}
	if !a.payments.rememberVerification(tx.TxHash, fingerprint, c.Result) {
		return abort("invalid_payment_operation")
	}
	return nil, nil
}

// forLevel returns the immutable payment gate for one confirmation level. A
// paid retry keeps its level in the URL, even if the default changes.
func (a *demoApp) forLevel(level int) func(http.Handler) http.Handler {
	a.mu.Lock()
	defer a.mu.Unlock()
	if gate, ok := a.middleware[level]; ok {
		return gate
	}
	routes := x402http.RoutesConfig{}
	for _, method := range a.methods {
		routes["GET "+method.Path] = x402http.RouteConfig{
			Accepts: x402http.PaymentOptions{{
				Scheme:            "exact",
				Network:           network,
				PayTo:             a.options.payTo,
				Price:             map[string]interface{}{"amount": method.Amount, "asset": method.Asset},
				MaxTimeoutSeconds: 600,
				Extra: map[string]interface{}{
					"assetTransferMethod": cardano.AssetTransferMethodDefault,
					"areFeesSponsored":    false,
					"confirmationPolicy":  map[string]interface{}{"l1Confirmations": level},
				},
			}},
			Description: method.Price + " payment for a demo message",
			MimeType:    "application/json",
		}
	}
	gate := nethttpmw.PaymentMiddleware(routes, a.server,
		nethttpmw.WithTimeout(a.options.paymentTimeout), nethttpmw.WithSyncFacilitatorOnStart(false))
	a.middleware[level] = gate
	return gate
}

func (a *demoApp) config() map[string]interface{} {
	a.mu.Lock()
	defer a.mu.Unlock()
	return map[string]interface{}{
		"l1Confirmations": a.l1Confirmations,
		"facilitator":     map[string]interface{}{"l1Confirmations": a.rng},
		"methods":         a.methods,
	}
}

func (a *demoApp) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok", "network": network})
	})
	mux.HandleFunc("GET /demo/config", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, http.StatusOK, a.config()) })
	mux.HandleFunc("POST /demo/config", a.setConfig)
	if a.options.masumi != nil {
		mux.Handle("/masumi/", http.StripPrefix("/masumi", agentRouter(*a.options.masumi)))
	}
	for _, method := range a.methods {
		mux.Handle(method.Path, a.paidRoute(method))
	}
	return outer(mux)
}

func (a *demoApp) setConfig(w http.ResponseWriter, r *http.Request) {
	var body map[string]json.RawMessage
	invalid := func() {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": fmt.Sprintf("Choose an integer confirmation level from %d to %d.", a.rng.Minimum, a.rng.Maximum)})
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&body); err != nil || len(body) != 1 {
		invalid()
		return
	}
	var value interface{}
	raw, ok := body["l1Confirmations"]
	if !ok || json.Unmarshal(raw, &value) != nil {
		invalid()
		return
	}
	level, ok := cardano.IntegerValue(value)
	if !ok || !a.acceptsLevel(int(level)) {
		invalid()
		return
	}
	a.mu.Lock()
	a.l1Confirmations = int(level)
	a.mu.Unlock()
	writeJSON(w, http.StatusOK, a.config())
}

// paidRoute validates the query, pins the confirmation level and runs the
// payment gate for one demo method.
func (a *demoApp) paidRoute(method demoMethod) http.Handler {
	resource := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		txHash, err := paidTransaction(r.Header.Get("PAYMENT-SIGNATURE"))
		if err != nil {
			serverError(w, err)
			return
		}
		op, _ := r.Context().Value(operationKey{}).(operation)
		body, ok := a.payments.result(txHash, func() interface{} {
			operationID := op.requestID
			if operationID == "" {
				operationID = txHash
			}
			return map[string]string{
				"message":     "Hello from x402 on Cardano Go! This message was paid for with " + method.Price + ".",
				"paidAt":      time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
				"operationId": operationID,
			}
		})
		if !ok {
			serverError(w, errors.New("payment has not been verified for an operation"))
			return
		}
		writeJSON(w, http.StatusOK, body)
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			w.Header().Set("Allow", "GET")
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		// Unparsable pairs make the request invalid instead of being dropped.
		query, err := url.ParseQuery(r.URL.RawQuery)
		a.mu.Lock()
		level := a.l1Confirmations
		a.mu.Unlock()
		valid := err == nil
		for key := range query {
			valid = valid && (key == "confirmations" || key == "requestId")
		}
		if raw, set := query["confirmations"]; set {
			if len(raw) != 1 || !levelPattern.MatchString(raw[0]) {
				valid = false
			} else if n, err := strconv.Atoi(raw[0]); err != nil {
				valid = false
			} else {
				level = n
			}
		}
		requestID := ""
		if raw, set := query["requestId"]; set {
			if len(raw) != 1 || !requestIDPattern.MatchString(raw[0]) {
				valid = false
			} else {
				requestID = raw[0]
			}
		}
		if !valid || !a.acceptsLevel(level) {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Invalid request ID or unsupported confirmation level."})
			return
		}
		ctx := context.WithValue(r.Context(), operationKey{}, operation{method: r.Method, path: r.URL.Path, requestID: requestID})
		a.forLevel(level)(resource).ServeHTTP(w, r.WithContext(ctx))
	})
}

// paidTransaction is the transaction id inside a PAYMENT-SIGNATURE header.
func paidTransaction(header string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(header)
	if err != nil {
		return "", err
	}
	var payload types.PaymentPayload
	if err := json.Unmarshal(raw, &payload); err != nil {
		return "", err
	}
	transaction, _ := payload.Payload["transaction"].(string)
	tx, err := cardano.DecodeTransaction(transaction)
	if err != nil {
		return "", err
	}
	return tx.TxHash, nil
}

// outer answers CORS preflights first, sets no-store, detaches settlement from
// a disconnecting client (as express does) and installs the receipt recorder.
func outer(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		if origin := r.Header.Get("Origin"); origin != "" {
			h.Set("Access-Control-Allow-Origin", origin)
			h.Add("Vary", "Origin")
			h.Set("Access-Control-Expose-Headers", "PAYMENT-REQUIRED, PAYMENT-RESPONSE")
		}
		h.Set("Cache-Control", "no-store")
		if r.Method == http.MethodOptions {
			h.Set("Access-Control-Allow-Methods", "GET,HEAD,PUT,PATCH,POST,DELETE")
			h.Set("Access-Control-Allow-Headers", "Content-Type, PAYMENT-SIGNATURE")
			w.WriteHeader(http.StatusNoContent)
			return
		}
		ctx, holder := withSettleHolder(context.WithoutCancel(r.Context()))
		next.ServeHTTP(&receiptWriter{ResponseWriter: w, holder: holder}, r.WithContext(ctx))
	})
}

func serverError(w http.ResponseWriter, err error) {
	log.Printf("[server] %v", err)
	writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "The server could not process this request. Check its log and retry the same payment."})
}

func writeJSON(w http.ResponseWriter, status int, value interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}
