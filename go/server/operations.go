package main

import (
	"sync"
	"time"

	x402 "github.com/x402-foundation/x402/go/v2"
)

// Ports server/src/paymentOperations.ts: application idempotency, separate
// from the facilitator's broadcast deduplication. One transaction pays for one
// operation; a resumed request reuses its verification and response body.

const (
	maxPaymentOperations = 4096
	operationRetention   = 24 * time.Hour
)

type paymentRecord struct {
	operation    string
	retainUntil  time.Time
	body         interface{}
	fingerprint  string
	verification *x402.VerifyResponse
}

type paymentOperations struct {
	mu         sync.Mutex
	payments   map[string]*paymentRecord
	operations map[string]string
	now        func() time.Time
}

func newPaymentOperations() *paymentOperations {
	return &paymentOperations{payments: map[string]*paymentRecord{}, operations: map[string]string{}, now: time.Now}
}

// claim binds transaction to operation, or returns why it cannot.
func (p *paymentOperations) claim(transaction, operation string, validUntil time.Time) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := p.now()
	for id, record := range p.payments {
		if record.retainUntil.Before(now) {
			delete(p.payments, id)
			delete(p.operations, record.operation)
		}
	}
	if prior, ok := p.payments[transaction]; ok {
		if prior.operation == operation {
			return ""
		}
		return "duplicate_payment_operation"
	}
	if _, taken := p.operations[operation]; taken {
		return "duplicate_payment_operation"
	}
	// An old settled transaction must not become a new purchase after eviction.
	if !validUntil.After(now) {
		return "payment_expired"
	}
	if len(p.payments) >= maxPaymentOperations {
		return "payment_operation_capacity"
	}
	p.payments[transaction] = &paymentRecord{operation: operation, retainUntil: validUntil.Add(operationRetention)}
	p.operations[operation] = transaction
	return ""
}

func (p *paymentOperations) rememberVerification(transaction, fingerprint string, result *x402.VerifyResponse) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	record, ok := p.payments[transaction]
	if !ok || result == nil || !result.IsValid {
		return false
	}
	copied := *result
	record.fingerprint, record.verification = fingerprint, &copied
	return true
}

// verified is the remembered verification of the same signed payment for the
// same operation, or nil.
func (p *paymentOperations) verified(transaction, operation, fingerprint string) *x402.VerifyResponse {
	p.mu.Lock()
	defer p.mu.Unlock()
	record, ok := p.payments[transaction]
	if !ok || record.retainUntil.Before(p.now()) || record.operation != operation || record.verification == nil || record.fingerprint != fingerprint {
		return nil
	}
	copied := *record.verification
	return &copied
}

// result returns the operation's response body, creating it once.
func (p *paymentOperations) result(transaction string, create func() interface{}) (interface{}, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	record, ok := p.payments[transaction]
	if !ok {
		return nil, false
	}
	if record.body == nil {
		record.body = create()
	}
	return record.body, true
}
