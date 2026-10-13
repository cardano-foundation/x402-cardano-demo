package demo.facilitator;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.x402.core.types.SettleResponse;
import org.x402.mechanisms.cardano.CardanoErrors;
import org.x402.mechanisms.cardano.chain.CardanoChainBackend;
import org.x402.mechanisms.cardano.chain.SettlementEvidence;

/**
 * The SDK reports expiry once the validity window closed and its evidence lookups said "unknown".
 * Its wait loop also treats failed lookups as "unknown", so a provider outage can read as expiry.
 * A terminal expiry lets the browser start a replacement payment, so require one successful
 * lookup first. Missing evidence can only keep a payment pending, never unlock it. Port of
 * facilitator/src/settlement.ts.
 */
final class SettleGuard {

  /** Lookups block on HTTP: own daemon threads, so a hung provider never holds shared pools. */
  private static final ExecutorService LOOKUPS = Executors.newCachedThreadPool(task -> {
    Thread thread = new Thread(task, "settle-guard-lookup");
    thread.setDaemon(true);
    return thread;
  });

  private final CardanoChainBackend backend;
  private final Duration bound;

  SettleGuard(CardanoChainBackend backend, Duration bound) {
    this.backend = backend;
    this.bound = bound;
  }

  SettleResponse apply(SettleResponse result) {
    if (result.success() || !CardanoErrors.SETTLEMENT_FAILED.equals(result.errorReason())
        || result.extra() == null || !"expired".equals(result.extra().get("status"))) {
      return result;
    }
    String message = "Settlement evidence changed while checking expiry. Check the same payment "
        + "again.";
    try {
      if (backend != null && backend.supportsTransactionEvidence()) {
        Future<SettlementEvidence> lookup = LOOKUPS.submit(
            () -> backend.getTransactionEvidence(result.transaction(), result.network()));
        SettlementEvidence evidence;
        try {
          evidence = lookup.get(bound.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
          lookup.cancel(true);
        }
        if (evidence != null && evidence.status() == SettlementEvidence.Status.UNKNOWN) {
          return result;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      message = unavailable();
    } catch (Exception e) {
      message = unavailable();
    }
    // Leave confirmation policy and success decisions to the next settle call.
    Map<String, Object> extra = new LinkedHashMap<>(result.extra());
    extra.put("status", "pending");
    extra.put("transactionId", result.transaction());
    return new SettleResponse(false, SettleResponse.SETTLEMENT_PENDING, message, result.payer(),
        result.transaction(), result.network(), result.amount(), result.extensions(),
        result.extensionResponses(), extra);
  }

  private static String unavailable() {
    return "The transaction lookup is unavailable, so expiry cannot be confirmed. Check the same "
        + "payment again.";
  }
}
