package demo.server.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.x402.core.types.VerifyResponse;

/** The store limits of server/src/paymentOperations.ts, ported to PaymentBinding. */
class PaymentBindingTest {

  private static final long NOW = 1_800_000_000_000L;
  private static final VerifyResponse VALID = VerifyResponse.valid("addr_test1payer");

  private final MutableClock clock = new MutableClock();
  private final PaymentBinding payments = new PaymentBinding(clock);

  private static final class MutableClock extends Clock {
    long now = NOW;

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(now);
    }
  }

  @Test
  void anExpiredTransactionIsNotANewPurchase() {
    assertThat(payments.claim("tx", "GET /api/message:a", NOW, "f", VALID))
        .isEqualTo("payment_expired");
  }

  @Test
  void theSameOperationMayResumeAndOthersAreRefused() {
    assertThat(payments.claim("tx", "op-a", NOW + 60_000, "f1", VALID)).isNull();
    assertThat(payments.claim("tx", "op-a", NOW + 60_000, "f2", VALID)).isNull();
    assertThat(payments.verified("tx", "op-a", "f2")).isEqualTo(VALID);
    assertThat(payments.verified("tx", "op-a", "f1")).isNull();
    assertThat(payments.verified("tx", "op-b", "f2")).isNull();
    assertThat(payments.claim("tx", "op-b", NOW + 60_000, "f", VALID))
        .isEqualTo("duplicate_payment_operation");
    assertThat(payments.claim("tx2", "op-a", NOW + 60_000, "f", VALID))
        .isEqualTo("duplicate_payment_operation");
  }

  @Test
  void theBodyIsCreatedOnce() {
    payments.claim("tx", "op", NOW + 60_000, "f", VALID);
    AtomicInteger created = new AtomicInteger();
    Object first = payments.result("tx", () -> created.incrementAndGet());
    Object second = payments.result("tx", () -> created.incrementAndGet());
    assertThat(first).isSameAs(second);
    assertThat(created).hasValue(1);
    assertThatThrownBy(() -> payments.result("unknown", Object::new))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void capacityIsBounded() {
    for (int i = 0; i < PaymentBinding.CAPACITY; i++) {
      assertThat(payments.claim("tx" + i, "op" + i, NOW + 60_000, "f", VALID)).isNull();
    }
    assertThat(payments.claim("extra", "op-extra", NOW + 60_000, "f", VALID))
        .isEqualTo("payment_operation_capacity");
  }

  @Test
  void recordsAreKeptForADayPastTheirValidity() {
    payments.claim("tx", "op", NOW + 60_000, "f", VALID);
    clock.now = NOW + 60_000 + PaymentBinding.RETENTION_MS;
    assertThat(payments.verified("tx", "op", "f")).isEqualTo(VALID);
    clock.now += 1;
    assertThat(payments.verified("tx", "op", "f")).isNull();
    // After eviction the operation name is free again, but the old transaction stays expired.
    assertThat(payments.claim("tx", "op", NOW + 60_000, "f", VALID)).isEqualTo("payment_expired");
  }

  @Test
  void onlyValidResultsAreRemembered() {
    assertThatThrownBy(() -> payments.claim("tx", "op", NOW + 60_000, "f",
        VerifyResponse.invalid("x", null))).isInstanceOf(IllegalArgumentException.class);
  }
}
