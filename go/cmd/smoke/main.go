// Command smoke pays the running demo server once on preprod with a headless
// Go client, as a live check of the Go stack before testing in the browser.
//
//	go run ./cmd/smoke -env ../../x402/e2e/.env [-server http://localhost:4021] [-path /api/message]
//
// It reads only CLIENT_CARDANO_MNEMONIC, BLOCKFROST_PROJECT_ID and the
// optional Blockfrost URL (CARDANO_RPC_URL or BLOCKFROST_PREPROD_URL) from the
// env file and never prints them.
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	x402 "github.com/x402-foundation/x402/go/v2"
	cardanoclient "github.com/x402-foundation/x402/go/v2/mechanisms/cardano/exact/client"
	cardanosigners "github.com/x402-foundation/x402/go/v2/signers/cardano"
)

const network = "cardano:preprod"

func main() {
	envFile := flag.String("env", "../../x402/e2e/.env", "env file holding the buyer wallet")
	server := flag.String("server", "http://localhost:4021", "demo resource server")
	path := flag.String("path", "/api/message", "paid route")
	confirmations := flag.Int("confirmations", 1, "confirmation level")
	flag.Parse()

	keys, err := readKeys(*envFile, []string{"CLIENT_CARDANO_MNEMONIC", "BLOCKFROST_PROJECT_ID"}, "CARDANO_RPC_URL", "BLOCKFROST_PREPROD_URL")
	if err != nil {
		log.Fatalf("cannot read the wallet settings from %s: %v", *envFile, err)
	}
	baseURL := keys["CARDANO_RPC_URL"]
	if baseURL == "" {
		baseURL = keys["BLOCKFROST_PREPROD_URL"]
	}
	if baseURL == "" {
		baseURL, _ = cardanosigners.DefaultBlockfrostURL(network)
	}
	signer, err := cardanosigners.NewClientSigner(cardanosigners.ClientSignerConfig{
		Mnemonic: keys["CLIENT_CARDANO_MNEMONIC"],
		Network:  network,
		Provider: cardanosigners.NewBlockfrost(baseURL, keys["BLOCKFROST_PROJECT_ID"], 0),
	})
	if err != nil {
		log.Fatalf("cannot create the buyer signer: %v", err)
	}
	fmt.Println("buyer:", signer.Address())
	client := x402.Newx402Client().DisableSpendControls().Register("cardano:*", cardanoclient.NewExactCardanoScheme(signer))

	id := make([]byte, 8)
	_, _ = rand.Read(id)
	url := fmt.Sprintf("%s%s?requestId=smoke-%s&confirmations=%d", *server, *path, hex.EncodeToString(id), *confirmations)
	// Longer than the server's payment timeout (3 × facilitator timeout +
	// margin) at any CONFIRMATION_TIMEOUT_MS.
	httpClient := &http.Client{Timeout: 35 * time.Minute}

	first, err := httpClient.Get(url)
	if err != nil {
		log.Fatalf("unpaid request: %v", err)
	}
	first.Body.Close()
	if first.StatusCode != http.StatusPaymentRequired {
		log.Fatalf("expected 402, got %d", first.StatusCode)
	}
	var required x402.PaymentRequired
	if err := decodeHeader(first.Header.Get("PAYMENT-REQUIRED"), &required); err != nil || len(required.Accepts) == 0 {
		log.Fatalf("unreadable PAYMENT-REQUIRED: %v", err)
	}
	fmt.Printf("offer: %s %s to %s\n", required.Accepts[0].Amount, required.Accepts[0].Asset, required.Accepts[0].PayTo)
	payload, err := client.CreatePaymentPayload(context.Background(), required.Accepts[0], required.Resource, nil)
	if err != nil {
		log.Fatalf("cannot build the payment: %v", err)
	}
	raw, _ := json.Marshal(payload)
	signature := base64.StdEncoding.EncodeToString(raw)

	// A pending settlement is resumed with the same URL and signature; the
	// client never signs a second payment.
	for attempt := 1; attempt <= 6; attempt++ {
		req, _ := http.NewRequest(http.MethodGet, url, nil)
		req.Header.Set("PAYMENT-SIGNATURE", signature)
		resp, err := httpClient.Do(req)
		if err != nil {
			log.Fatalf("paid request: %v", err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		var receipt x402.SettleResponse
		_ = decodeHeader(resp.Header.Get("PAYMENT-RESPONSE"), &receipt)
		fmt.Printf("attempt %d: HTTP %d, receipt success=%v reason=%q tx=%s extra=%v\n", attempt, resp.StatusCode, receipt.Success, receipt.ErrorReason, receipt.Transaction, receipt.Extra)
		if resp.StatusCode == http.StatusOK {
			fmt.Println("body:", strings.TrimSpace(string(body)))
			return
		}
		if receipt.ErrorReason != x402.ErrSettlementPending {
			var rejected x402.PaymentRequired
			_ = decodeHeader(resp.Header.Get("PAYMENT-REQUIRED"), &rejected)
			log.Fatalf("payment failed: %q %s", rejected.Error, strings.TrimSpace(string(body)))
		}
		time.Sleep(20 * time.Second)
	}
	log.Fatal("still pending after 6 attempts")
}

func decodeHeader(header string, target interface{}) error {
	raw, err := base64.StdEncoding.DecodeString(header)
	if err != nil {
		return err
	}
	return json.Unmarshal(raw, target)
}

// readKeys returns the required and optional keys from an env file; errors
// name missing keys but never echo lines.
func readKeys(path string, required []string, optional ...string) (map[string]string, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	wanted := map[string]bool{}
	for _, n := range append(append([]string{}, required...), optional...) {
		wanted[n] = true
	}
	found := map[string]string{}
	scanner := bufio.NewScanner(f)
	for scanner.Scan() {
		key, value, ok := strings.Cut(strings.TrimSpace(scanner.Text()), "=")
		key = strings.TrimSpace(strings.TrimPrefix(key, "export "))
		if !ok || !wanted[key] {
			continue
		}
		found[key] = strings.Trim(strings.TrimSpace(value), `"'`)
	}
	if scanner.Err() != nil {
		return nil, errors.New("unreadable env file")
	}
	for _, n := range required {
		if found[n] == "" {
			return nil, fmt.Errorf("missing %s", n)
		}
	}
	return found, nil
}
