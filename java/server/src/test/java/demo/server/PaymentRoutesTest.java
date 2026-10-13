package demo.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import demo.server.settings.DemoSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.PaymentRequired;
import org.x402.core.types.PaymentRequirements;
import org.x402.core.types.SettleResponse;
import org.x402.http.HeaderCodec;
import org.x402.mechanisms.cardano.CardanoConstants;
import org.x402.mechanisms.cardano.CardanoTransactionDecoder;

/** The paid routes and settings as the demo page (frontend/src) uses them. */
class PaymentRoutesTest extends ServerTestSupport {

  private static String query(int level) {
    return "?requestId=" + UUID.randomUUID() + "&confirmations=" + level;
  }

  private static PaymentRequirements offer(HttpResponse<String> response) {
    assertThat(response.statusCode()).isEqualTo(402);
    PaymentRequired required = HeaderCodec.decodePaymentRequired(
        response.headers().firstValue("PAYMENT-REQUIRED").orElseThrow());
    assertThat(required.accepts()).hasSize(1);
    return required.accepts().get(0);
  }

  @SuppressWarnings("unchecked")
  private static Object level(PaymentRequirements offer) {
    return ((Map<String, Object>) offer.extra().get("confirmationPolicy")).get("l1Confirmations");
  }

  /** Levels other than flow.ts's fallback (1) and the runtime default. */
  @ParameterizedTest
  @ValueSource(ints = {0, 3})
  void offerCarriesRequestedConfirmationLevel(int level) {
    PaymentRequirements ada = offer(get("/api/message" + query(level)));
    assertThat(ada.scheme()).isEqualTo("exact");
    assertThat(ada.network()).isEqualTo("cardano:preprod");
    assertThat(ada.asset()).isEqualTo("lovelace");
    assertThat(ada.amount()).isEqualTo("2000000");
    assertThat(ada.payTo()).isEqualTo(PAY_TO);
    assertThat(ada.maxTimeoutSeconds()).isEqualTo(600);
    assertThat(ada.extra().getOrDefault("assetTransferMethod", "default")).isEqualTo("default");
    assertThat(ada.extra()).containsEntry("areFeesSponsored", false);
    assertThat(level(ada)).isEqualTo(level);

    PaymentRequirements token = offer(get("/api/message-usdm" + query(level)));
    assertThat(token.asset()).isEqualTo(CardanoConstants.USDM_PREPROD_ASSET);
    assertThat(token.amount()).isEqualTo("100000");
    assertThat(level(token)).isEqualTo(level);
  }

  @Test
  void withoutALevelTheOfferUsesTheDemoDefault() {
    assertThat(postConfig("{\"l1Confirmations\":4}").statusCode()).isEqualTo(200);
    assertThat(level(offer(get("/api/message?requestId=" + UUID.randomUUID())))).isEqualTo(4);
  }

  @Test
  void configListsMethodsAndRange() {
    assertThat(get("/demo/config").body()).isEqualTo("{\"l1Confirmations\":1,\"facilitator\":"
        + "{\"l1Confirmations\":{\"minimum\":0,\"maximum\":20}},\"methods\":[{\"id\":\"default\","
        + "\"path\":\"/api/message\",\"label\":\"ADA payment\",\"price\":\"2 tADA\","
        + "\"asset\":\"lovelace\",\"amount\":\"2000000\"},{\"id\":\"usdm\","
        + "\"path\":\"/api/message-usdm\",\"label\":\"Native token\",\"price\":\"0.10 tUSDM\","
        + "\"asset\":\"" + CardanoConstants.USDM_PREPROD_ASSET + "\",\"amount\":\"100000\"}]}");
    HttpResponse<String> changed = postConfig("{\"l1Confirmations\":2.0}");
    assertThat(changed.statusCode()).isEqualTo(200);
    assertThat(changed.body()).startsWith("{\"l1Confirmations\":2,");
    for (String bad : new String[] {"{\"l1Confirmations\":21}", "{\"l1Confirmations\":1.5}",
        "{\"l1Confirmations\":\"2\"}", "{\"l1Confirmations\":2,\"x\":1}"}) {
      HttpResponse<String> response = postConfig(bad);
      assertThat(response.statusCode()).as(bad).isEqualTo(400);
      assertThat(response.body()).as(bad).isEqualTo(
          "{\"error\":\"Choose an integer confirmation level from 0 to 20.\"}");
    }
  }

  @Test
  void defaultLevelRule() {
    assertThat(DemoSettings.defaultLevel(null, null, 0, 20)).isEqualTo(1);
    assertThat(DemoSettings.defaultLevel(5, 3, 0, 20)).isEqualTo(5);
    assertThat(DemoSettings.defaultLevel(25, 3, 0, 20)).isEqualTo(3);
    assertThat(DemoSettings.defaultLevel(25, 30, 0, 20)).isEqualTo(1);
    assertThat(DemoSettings.defaultLevel(null, null, 0, 0)).isEqualTo(0);
    assertThat(DemoSettings.defaultLevel(null, null, 2, 5)).isEqualTo(2);
  }

  @Test
  void corsAllowsThePaymentHeaderAndExposesTheReceipts() {
    HttpResponse<String> preflight = send(HttpRequest.newBuilder(URI.create(url("/api/message")))
        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
        .header("Origin", "http://localhost:5173")
        .header("Access-Control-Request-Method", "GET")
        .header("Access-Control-Request-Headers", "payment-signature").build());
    assertThat(preflight.statusCode()).isEqualTo(200);
    assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin"))
        .contains("http://localhost:5173");
    assertThat(preflight.headers().firstValue("Access-Control-Allow-Headers").orElseThrow()
        .toLowerCase()).contains("payment-signature");

    HttpResponse<String> configPreflight = send(HttpRequest.newBuilder(
        URI.create(url("/demo/config"))).method("OPTIONS", HttpRequest.BodyPublishers.noBody())
        .header("Origin", "http://localhost:5173")
        .header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "content-type").build());
    assertThat(configPreflight.statusCode()).isEqualTo(200);

    HttpResponse<String> unpaid = get("/api/message" + query(1), "Origin",
        "http://localhost:5173");
    assertThat(unpaid.statusCode()).isEqualTo(402);
    assertThat(unpaid.headers().firstValue("Access-Control-Allow-Origin"))
        .contains("http://localhost:5173");
    assertThat(unpaid.headers().firstValue("Access-Control-Expose-Headers").orElseThrow())
        .contains("PAYMENT-REQUIRED").contains("PAYMENT-RESPONSE");
  }

  /** Spring routes path variants to the paid handlers; they must never be free. */
  @Test
  void pathVariantsStayPaid() {
    for (String variant : new String[] {"/api/message;x", "/api/m%65ssage",
        "/api/message-usdm;jsessionid=1"}) {
      assertThat(get(variant + query(1)).statusCode()).as(variant).isNotEqualTo(200);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"exact_cardano_settlement_failed",
      "exact_cardano_settlement_definitively_rejected"})
  void failureReceiptKeepsTransactionAndExtra(String reason) {
    String status = reason.endsWith("failed") ? "expired" : "rejected";
    FACILITATOR.settle.set(request -> StubFacilitator.failure(
        StubFacilitator.transaction(request), reason, status));
    String path = "/api/message" + query(1);
    PaymentPayload payment = new TestBuyer().pay(
        get(path).headers().firstValue("PAYMENT-REQUIRED").orElseThrow());
    String tx = CardanoTransactionDecoder.decode(
        String.valueOf(payment.payload().get("transaction"))).txHash();

    HttpResponse<String> paid = get(path, "PAYMENT-SIGNATURE",
        HeaderCodec.encodePaymentSignature(payment));

    assertThat(paid.statusCode()).isEqualTo(402);
    SettleResponse receipt = HeaderCodec.decodePaymentResponse(
        paid.headers().firstValue("PAYMENT-RESPONSE").orElseThrow());
    assertThat(receipt.success()).isFalse();
    assertThat(receipt.errorReason()).isEqualTo(reason);
    assertThat(receipt.transaction()).isEqualTo(tx);
    assertThat(receipt.network()).isEqualTo("cardano:preprod");
    assertThat(receipt.extra()).containsEntry("status", status);
  }
}
