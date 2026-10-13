package demo.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.SettleResponse;
import org.x402.http.HeaderCodec;
import org.x402.mechanisms.cardano.CardanoTransactionDecoder;

/** One signed transaction pays for exactly one operation (server/src/paymentOperations.ts). */
class PaymentOperationsFlowTest extends ServerTestSupport {

  private record Paid(String path, PaymentPayload payment, String header, String tx) {}

  private Paid prepare(String path) {
    PaymentPayload payment = new TestBuyer().pay(
        get(path).headers().firstValue("PAYMENT-REQUIRED").orElseThrow());
    return new Paid(path, payment, HeaderCodec.encodePaymentSignature(payment),
        CardanoTransactionDecoder.decode(String.valueOf(payment.payload().get("transaction")))
            .txHash());
  }

  private HttpResponse<String> send(Paid paid, String path) {
    return get(path, "PAYMENT-SIGNATURE", paid.header());
  }

  private static SettleResponse receipt(HttpResponse<String> response) {
    return HeaderCodec.decodePaymentResponse(
        response.headers().firstValue("PAYMENT-RESPONSE").orElseThrow());
  }

  private static String error(HttpResponse<String> response) {
    return HeaderCodec.decodePaymentRequired(
        response.headers().firstValue("PAYMENT-REQUIRED").orElseThrow()).error();
  }

  @Test
  void resumedRetryReusesVerification() {
    String requestId = UUID.randomUUID().toString();
    Paid paid = prepare("/api/message?requestId=" + requestId + "&confirmations=0");
    AtomicBoolean confirmed = new AtomicBoolean();
    FACILITATOR.settle.set(request -> confirmed.get()
        ? StubFacilitator.success(paid.tx())
        : "{\"success\":false,\"errorReason\":\"settlement_pending\",\"transaction\":\""
            + paid.tx() + "\",\"network\":\"cardano:preprod\",\"extra\":{\"status\":\"pending\"}}");
    // After the first verify the inputs count as spent: a second /verify would fail.
    FACILITATOR.verify.set(request -> FACILITATOR.verifies.get() == 1
        ? "{\"isValid\":true,\"payer\":\"addr_test1payer\"}"
        : "{\"isValid\":false,\"invalidReason\":\"exact_cardano_inputs_spent\"}");

    HttpResponse<String> pending = send(paid, paid.path());
    assertThat(receipt(pending).errorReason()).isEqualTo("settlement_pending");
    assertThat(receipt(pending).transaction()).isEqualTo(paid.tx());

    confirmed.set(true);
    HttpResponse<String> first = send(paid, paid.path());
    HttpResponse<String> again = send(paid, paid.path());

    assertThat(first.statusCode()).isEqualTo(200);
    assertThat(receipt(first).success()).isTrue();
    assertThat(again.statusCode()).isEqualTo(200);
    assertThat(again.body()).isEqualTo(first.body());
    assertThat(first.body()).contains("\"operationId\":\"" + requestId + "\"")
        .contains("paid for with 2 tADA.");
    assertThat(FACILITATOR.verifies).hasValue(1);
  }

  @Test
  void changedSignedBytesAreVerifiedAgain() {
    Paid paid = prepare("/api/message?requestId=" + UUID.randomUUID() + "&confirmations=1");
    assertThat(send(paid, paid.path()).statusCode()).isEqualTo(200);
    PaymentPayload changed = new PaymentPayload(paid.payment().x402Version(),
        paid.payment().resource(), paid.payment().accepted(),
        Map.of("transaction", paid.payment().payload().get("transaction"),
            "nonce", "changed#0"), paid.payment().extensions());

    get(paid.path(), "PAYMENT-SIGNATURE", HeaderCodec.encodePaymentSignature(changed));

    assertThat(FACILITATOR.verifies).hasValue(2);
  }

  @Test
  void transactionReuseRefused() {
    Paid paid = prepare("/api/message?requestId=" + UUID.randomUUID() + "&confirmations=1");
    assertThat(send(paid, paid.path()).statusCode()).isEqualTo(200);

    HttpResponse<String> reused = send(paid,
        "/api/message?requestId=" + UUID.randomUUID() + "&confirmations=1");

    assertThat(reused.statusCode()).isEqualTo(402);
    assertThat(error(reused)).contains("duplicate_payment_operation");
  }

  @Test
  void withoutARequestIdTheTransactionNamesTheOperation() {
    Paid paid = prepare("/api/message");
    HttpResponse<String> response = send(paid, paid.path());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("\"operationId\":\"" + paid.tx() + "\"");
  }

  @Test
  void undecodableTransactionAborts() {
    String path = "/api/message?requestId=" + UUID.randomUUID() + "&confirmations=1";
    PaymentPayload real = prepare(path).payment();
    PaymentPayload garbage = new PaymentPayload(real.x402Version(), real.resource(),
        real.accepted(), Map.of("transaction", "AAAA", "nonce", "x#0"), real.extensions());

    HttpResponse<String> response = get(path, "PAYMENT-SIGNATURE",
        HeaderCodec.encodePaymentSignature(garbage));

    assertThat(response.statusCode()).isEqualTo(402);
    assertThat(error(response)).contains("invalid_payment_operation");
    assertThat(FACILITATOR.settles).hasValue(0);
  }
}
