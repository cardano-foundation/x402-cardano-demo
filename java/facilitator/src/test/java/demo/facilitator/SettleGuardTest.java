package demo.facilitator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.x402.core.types.SettleResponse;
import org.x402.mechanisms.cardano.chain.CardanoChainBackend;
import org.x402.mechanisms.cardano.chain.SettlementEvidence;
import org.x402.mechanisms.cardano.chain.SubmissionResult;
import org.x402.mechanisms.cardano.chain.UtxoSnapshot;

/** The port of facilitator/src/settlement.ts: only a successful lookup may confirm expiry. */
class SettleGuardTest {

  private static final String TX = "ab".repeat(32);
  private static final String NETWORK = "cardano:preprod";

  private static SettleResponse expired() {
    return new SettleResponse(false, "exact_cardano_settlement_failed",
        "the transaction's validity window closed before it was included", "addr_test1payer",
        TX, NETWORK, null, null, null, Map.of("status", "expired"));
  }

  private static CardanoChainBackend backend(java.util.function.Supplier<SettlementEvidence> lookup,
      AtomicInteger calls) {
    return new CardanoChainBackend() {
      @Override
      public UtxoSnapshot getUtxo(String ref, String network) {
        throw new UnsupportedOperationException();
      }

      @Override
      public long getCurrentSlot(String network) {
        throw new UnsupportedOperationException();
      }

      @Override
      public SubmissionResult submitTransaction(String signedTransactionBase64, String network) {
        throw new UnsupportedOperationException();
      }

      @Override
      public boolean supportsTransactionEvidence() {
        return true;
      }

      @Override
      public SettlementEvidence getTransactionEvidence(String txHash, String network) {
        calls.incrementAndGet();
        assertThat(txHash).isEqualTo(TX);
        assertThat(network).isEqualTo(NETWORK);
        return lookup.get();
      }
    };
  }

  @Test
  void confirmedUnknownKeepsExpiry() {
    AtomicInteger calls = new AtomicInteger();
    SettleResponse result = new SettleGuard(backend(SettlementEvidence::unknown, calls),
        Duration.ofSeconds(1)).apply(expired());
    assertThat(result).isEqualTo(expired());
    assertThat(calls).hasValue(1);
  }

  @Test
  void failedLookupKeepsPaymentPending() {
    AtomicInteger calls = new AtomicInteger();
    SettleResponse result = new SettleGuard(backend(() -> {
      throw new IllegalStateException("Blockfrost 500");
    }, calls), Duration.ofSeconds(1)).apply(expired());
    assertThat(result.success()).isFalse();
    assertThat(result.errorReason()).isEqualTo("settlement_pending");
    assertThat(result.errorMessage()).isEqualTo("The transaction lookup is unavailable, so expiry "
        + "cannot be confirmed. Check the same payment again.");
    assertThat(result.transaction()).isEqualTo(TX);
    assertThat(result.network()).isEqualTo(NETWORK);
    assertThat(result.payer()).isEqualTo("addr_test1payer");
    assertThat(result.extra()).containsEntry("status", "pending").containsEntry("transactionId", TX);
  }

  @Test
  void slowLookupKeepsPaymentPending() {
    AtomicInteger calls = new AtomicInteger();
    SettleResponse result = new SettleGuard(backend(() -> {
      try {
        Thread.sleep(2_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return SettlementEvidence.unknown();
    }, calls), Duration.ofMillis(100)).apply(expired());
    assertThat(result.errorReason()).isEqualTo("settlement_pending");
  }

  @Test
  void evidenceThatAppearedKeepsPaymentPending() {
    AtomicInteger calls = new AtomicInteger();
    SettleResponse result = new SettleGuard(
        backend(() -> new SettlementEvidence(SettlementEvidence.Status.MEMPOOL, -1), calls),
        Duration.ofSeconds(1)).apply(expired());
    assertThat(result.errorReason()).isEqualTo("settlement_pending");
    assertThat(result.errorMessage()).isEqualTo("Settlement evidence changed while checking "
        + "expiry. Check the same payment again.");
  }

  @Test
  void otherResultsPassThroughWithoutLookup() {
    AtomicInteger calls = new AtomicInteger();
    SettleGuard guard = new SettleGuard(backend(SettlementEvidence::unknown, calls),
        Duration.ofSeconds(1));
    SettleResponse ok = SettleResponse.success(TX, NETWORK, "addr_test1payer");
    SettleResponse rejected = new SettleResponse(false,
        "exact_cardano_settlement_definitively_rejected", null, null, TX, NETWORK, null, null,
        null, Map.of("status", "rejected"));
    SettleResponse failedNotExpired = new SettleResponse(false, "exact_cardano_settlement_failed",
        null, null, TX, NETWORK, null, null, null, null);
    assertThat(guard.apply(ok)).isEqualTo(ok);
    assertThat(guard.apply(rejected)).isEqualTo(rejected);
    assertThat(guard.apply(failedNotExpired)).isEqualTo(failedNotExpired);
    assertThat(calls).hasValue(0);
  }

  @Test
  void missingBackendKeepsPaymentPending() {
    SettleResponse result = new SettleGuard(null, Duration.ofSeconds(1)).apply(expired());
    assertThat(result.errorReason()).isEqualTo("settlement_pending");
  }
}
