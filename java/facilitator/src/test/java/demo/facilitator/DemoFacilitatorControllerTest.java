package demo.facilitator;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.x402.core.FacilitatorContext;
import org.x402.core.SchemeNetworkFacilitator;
import org.x402.core.facilitator.X402Facilitator;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.PaymentRequirements;
import org.x402.core.types.SettleResponse;
import org.x402.core.types.VerifyResponse;

/** The demo's facilitator endpoints answer with the TS facilitator's bodies. */
@WebMvcTest(controllers = DemoFacilitatorController.class,
    properties = "BLOCKFROST_PROJECT_ID=preprodTest")
@Import(DemoFacilitatorControllerTest.Beans.class)
class DemoFacilitatorControllerTest {

  private static final String TX = "cd".repeat(32);
  private static final String REQUIREMENTS = "{\"scheme\":\"exact\",\"network\":\"cardano:preprod\","
      + "\"asset\":\"lovelace\",\"amount\":\"2000000\",\"payTo\":\"addr_test1seller\","
      + "\"maxTimeoutSeconds\":600}";
  private static final String BODY = "{\"x402Version\":2,\"paymentPayload\":{\"x402Version\":2,"
      + "\"accepted\":" + REQUIREMENTS + ",\"payload\":{\"transaction\":\"AA==\"}},"
      + "\"paymentRequirements\":" + REQUIREMENTS + "}";

  static final AtomicReference<SettleResponse> SETTLE = new AtomicReference<>();
  static final AtomicReference<RuntimeException> VERIFY_ERROR = new AtomicReference<>();

  @TestConfiguration
  static class Beans {
    @Bean
    X402Facilitator facilitator() {
      return new X402Facilitator().register("cardano:preprod", new SchemeNetworkFacilitator() {
        @Override
        public String scheme() {
          return "exact";
        }

        @Override
        public String caipFamily() {
          return "cardano:*";
        }

        @Override
        public Map<String, Object> getExtra(String network) {
          return Map.of("l1Confirmations", Map.of("minimum", 0, "maximum", 20));
        }

        @Override
        public List<String> getSigners(String network) {
          return List.of();
        }

        @Override
        public VerifyResponse verify(PaymentPayload payload, PaymentRequirements requirements,
            FacilitatorContext context) {
          RuntimeException error = VERIFY_ERROR.get();
          if (error != null) {
            throw error;
          }
          return VerifyResponse.invalid("exact_cardano_invalid_payload", "bad transaction");
        }

        @Override
        public SettleResponse settle(PaymentPayload payload, PaymentRequirements requirements,
            FacilitatorContext context) {
          return SETTLE.get();
        }
      });
    }

    @Bean
    SettleGuard settleGuard() {
      return new SettleGuard(null, Duration.ofSeconds(1));
    }

    @Bean
    FacilitatorSettings settings() {
      return new FacilitatorSettings("cardano:preprod", 75_000, false);
    }
  }

  @Autowired MockMvc mvc;

  @BeforeEach
  void reset() {
    SETTLE.set(null);
    VERIFY_ERROR.set(null);
  }

  @Test
  void healthPublishesTheConfirmationWait() throws Exception {
    mvc.perform(get("/health")).andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"ok\",\"network\":\"cardano:preprod\","
            + "\"confirmationTimeoutMs\":75000,\"acceptMempool\":false}", true));
  }

  @Test
  void supportedListsTheScheme() throws Exception {
    mvc.perform(get("/supported")).andExpect(status().isOk())
        .andExpect(jsonPath("$.kinds[0].x402Version").value(2))
        .andExpect(jsonPath("$.kinds[0].scheme").value("exact"))
        .andExpect(jsonPath("$.kinds[0].network").value("cardano:preprod"))
        .andExpect(jsonPath("$.kinds[0].extra.l1Confirmations.maximum").value(20));
  }

  @Test
  void invalidPaymentIsAProtocolAnswer() throws Exception {
    mvc.perform(post("/verify").contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.isValid").value(false))
        .andExpect(jsonPath("$.invalidReason").value("exact_cardano_invalid_payload"));
  }

  @Test
  void missingFieldsAreA400() throws Exception {
    for (String path : List.of("/verify", "/settle")) {
      mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}"))
          .andExpect(status().isBadRequest())
          .andExpect(content().json(
              "{\"error\":\"Missing paymentPayload or paymentRequirements\"}", true));
    }
  }

  @Test
  void internalErrorsStayInTheLog() throws Exception {
    VERIFY_ERROR.set(new IllegalStateException("provider key rejected: secret detail"));
    mvc.perform(post("/verify").contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isInternalServerError())
        .andExpect(content().json("{\"error\":\"Facilitator request failed; see its log.\"}",
            true));
  }

  @Test
  void settleRunsTheExpiryGuard() throws Exception {
    SETTLE.set(new SettleResponse(false, "exact_cardano_settlement_failed", "expired", null, TX,
        "cardano:preprod", null, null, null, Map.of("status", "expired")));
    mvc.perform(post("/settle").contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.errorReason").value("settlement_pending"))
        .andExpect(jsonPath("$.transaction").value(TX))
        .andExpect(jsonPath("$.extra.status").value("pending"));
  }

  @Test
  void settledPaymentPassesThrough() throws Exception {
    SETTLE.set(SettleResponse.success(TX, "cardano:preprod", "addr_test1payer"));
    mvc.perform(post("/settle").contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.transaction").value(TX));
  }
}
