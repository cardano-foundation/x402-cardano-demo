// Command facilitator is the Go twin of facilitator/src/facilitator.ts: an
// HTTP wrapper around the Go SDK's Cardano exact facilitator. It never holds
// keys; it verifies, broadcasts and observes client-signed transactions.
package main

import (
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	x402 "github.com/x402-foundation/x402/go/v2"
	cardanofacilitator "github.com/x402-foundation/x402/go/v2/mechanisms/cardano/exact/facilitator"
	cardanosigners "github.com/x402-foundation/x402/go/v2/signers/cardano"

	"github.com/cardano-foundation/x402-cardano-demo/go/internal/dotenv"
)

const network = "cardano:preprod"

func main() {
	if err := dotenv.Load("facilitator/.env"); err != nil {
		log.Fatalf("Cannot read facilitator/.env: %v", err)
	}
	projectID := strings.TrimSpace(os.Getenv("BLOCKFROST_PROJECT_ID"))
	if projectID == "" {
		log.Fatal("Set BLOCKFROST_PROJECT_ID in facilitator/.env to a preprod project ID.")
	}
	confirmationTimeoutMs := 75_000
	if raw := strings.TrimSpace(os.Getenv("CONFIRMATION_TIMEOUT_MS")); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 1_000 || n > 600_000 {
			log.Fatal("CONFIRMATION_TIMEOUT_MS must be an integer from 1000 to 600000.")
		}
		confirmationTimeoutMs = n
	}
	acceptMempool := os.Getenv("ACCEPT_MEMPOOL") == "true"
	baseURL := strings.TrimSpace(os.Getenv("BLOCKFROST_BASE_URL"))
	if baseURL == "" {
		baseURL, _ = cardanosigners.DefaultBlockfrostURL(network)
	}
	signer, err := cardanosigners.NewFacilitatorSigner(cardanosigners.FacilitatorSignerConfig{
		Network:  network,
		Provider: cardanosigners.NewBlockfrost(baseURL, projectID, 0),
	})
	if err != nil {
		log.Fatalf("Cannot create the Cardano facilitator signer: %v", err)
	}
	facilitator := x402.Newx402Facilitator()
	facilitator.Register([]x402.Network{network}, cardanofacilitator.NewExactCardanoScheme(signer.AsFacilitatorSigner(), &cardanofacilitator.Config{
		AcceptMempool:       acceptMempool,
		ConfirmationTimeout: time.Duration(confirmationTimeoutMs) * time.Millisecond,
	}))

	port := os.Getenv("PORT")
	if port == "" {
		port = "4022"
	}
	handler := newHandler(facilitator, health{Status: "ok", Network: network, ConfirmationTimeoutMs: confirmationTimeoutMs, AcceptMempool: acceptMempool})
	log.Printf("Cardano facilitator (Go): http://localhost:%s (%s, wait %dms)", port, network, confirmationTimeoutMs)
	log.Fatal(http.ListenAndServe("127.0.0.1:"+port, handler))
}
