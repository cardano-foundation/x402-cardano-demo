package demo.server.payment;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import org.x402.core.hooks.HookResults.AfterVerifyResult;
import org.x402.core.hooks.HookResults.BeforeResult;
import org.x402.core.json.X402Json;
import org.x402.core.server.X402ResourceServer;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.VerifyResponse;
import org.x402.http.HttpRequestContext;
import org.x402.http.HttpTransportContext;
import org.x402.mechanisms.cardano.CardanoNetworks;
import org.x402.mechanisms.cardano.CardanoTransactionDecoder;
import org.x402.mechanisms.cardano.DecodedCardanoTransaction;
import org.x402.spring.X402ResourceServerCustomizer;

/**
 * One signed transaction pays for exactly one operation ("GET path:requestId"), and a resumed
 * request ("check the same payment again") skips re-verification, which would fail once the
 * transaction's inputs are spent, and returns the original body. Port of
 * server/src/paymentOperations.ts and the verify hooks in server/src/app.ts. In-memory only.
 */
@Component
public class PaymentBinding implements X402ResourceServerCustomizer {

  static final int CAPACITY = 4096;
  static final long RETENTION_MS = 24 * 60 * 60_000L;

  private static final class Payment {
    final String operation;
    final long retainUntil;
    String fingerprint;
    VerifyResponse verification;
    Object body;

    Payment(String operation, long retainUntil) {
      this.operation = operation;
      this.retainUntil = retainUntil;
    }
  }

  private final Map<String, Payment> payments = new HashMap<>();
  private final Map<String, String> operations = new HashMap<>();
  private final Clock clock;

  @Autowired
  PaymentBinding() {
    this(Clock.systemUTC());
  }

  PaymentBinding(Clock clock) {
    this.clock = clock;
  }

  @Override
  public void customize(X402ResourceServer server) {
    server.onBeforeVerify(context -> {
      try {
        String[] id = identity(context.paymentPayload(), context.requirements(),
            context.transportContext());
        VerifyResponse remembered = verified(id[0], id[1], id[2]);
        if (remembered != null) {
          return BeforeResult.skip(remembered);
        }
      } catch (RuntimeException e) {
        // A malformed fresh payment: let the facilitator explain it.
      }
      return BeforeResult.proceed();
    });
    server.onAfterVerify(context -> {
      if (!context.result().isValid()) {
        return AfterVerifyResult.proceed();
      }
      try {
        String[] id = identity(context.paymentPayload(), context.requirements(),
            context.transportContext());
        BigInteger ttl = CardanoTransactionDecoder.decode(transaction(context.paymentPayload()))
            .ttlSlot();
        long validUntil = ttl == null ? 0
            : CardanoNetworks.slotToPosixMs(context.requirements().network(), ttl).longValueExact();
        String refused = claim(id[0], id[1], validUntil, id[2], context.result());
        return refused == null ? AfterVerifyResult.proceed()
            : AfterVerifyResult.abort(refused, null);
      } catch (RuntimeException e) {
        // Core logs and ignores hook exceptions: abort explicitly.
        return AfterVerifyResult.abort("invalid_payment_operation", null);
      }
    });
  }

  /** {transaction hash, operation, fingerprint of the signed bytes and the terms}. */
  private static String[] identity(PaymentPayload payload, Object requirements, Object transport) {
    HttpRequestContext request = ((HttpTransportContext) transport).request();
    String tx = txHash(payload);
    String requestId = UriComponentsBuilder.fromUriString(request.url()).build().getQueryParams()
        .getFirst("requestId");
    String operation = request.method() + " " + URI.create(request.url()).getRawPath() + ":"
        + (requestId != null && !requestId.isEmpty() ? requestId : tx);
    return new String[] {tx, operation, sha256(X402Json.write(List.of(payload, requirements)))};
  }

  public static String txHash(PaymentPayload payload) {
    DecodedCardanoTransaction tx = CardanoTransactionDecoder.decode(transaction(payload));
    return tx.txHash();
  }

  private static String transaction(PaymentPayload payload) {
    return String.valueOf(payload.payload().get("transaction"));
  }

  /** Binds a verified transaction to its operation; returns why not, or {@code null}. */
  synchronized String claim(String tx, String operation, long validUntil, String fingerprint,
      VerifyResponse result) {
    if (!result.isValid()) {
      throw new IllegalArgumentException("Only a verified payment can be claimed");
    }
    long now = clock.millis();
    payments.values().removeIf(p -> {
      boolean expired = p.retainUntil < now;
      if (expired) {
        operations.remove(p.operation);
      }
      return expired;
    });
    Payment payment = payments.get(tx);
    if (payment == null) {
      if (operations.containsKey(operation)) {
        return "duplicate_payment_operation";
      }
      // An old settled transaction must not become a new purchase after eviction.
      if (validUntil <= now) {
        return "payment_expired";
      }
      if (payments.size() >= CAPACITY) {
        return "payment_operation_capacity";
      }
      payment = new Payment(operation, validUntil + RETENTION_MS);
      payments.put(tx, payment);
      operations.put(operation, tx);
    } else if (!payment.operation.equals(operation)) {
      return "duplicate_payment_operation";
    }
    payment.fingerprint = fingerprint;
    payment.verification = result;
    return null;
  }

  /** The remembered verification when the same operation resumes with the same signed bytes. */
  synchronized VerifyResponse verified(String tx, String operation, String fingerprint) {
    Payment payment = payments.get(tx);
    boolean same = payment != null && payment.retainUntil >= clock.millis()
        && payment.operation.equals(operation) && fingerprint.equals(payment.fingerprint);
    return same ? payment.verification : null;
  }

  /** The operation's response body, created once. */
  public synchronized Object result(String tx, Supplier<Object> create) {
    Payment payment = payments.get(tx);
    if (payment == null) {
      throw new IllegalStateException("Payment has not been verified for an operation");
    }
    if (payment.body == null) {
      payment.body = create.get();
    }
    return payment.body;
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
