package demo.facilitator;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.x402.core.facilitator.X402Facilitator;
import org.x402.core.json.X402Json;
import org.x402.core.types.SettleResponse;
import org.x402.http.facilitator.FacilitatorHttpHandler;
import org.x402.http.facilitator.FacilitatorHttpResponse;

/**
 * /verify, /settle and /supported at the root, as facilitator/src/facilitator.ts serves them. The
 * SDK's framework-free handler does the wire work; this class adds the expiry guard and keeps the
 * TS demo's error bodies, so internal errors stay in the log.
 */
@RestController
class DemoFacilitatorController {

  private static final Logger LOG = LoggerFactory.getLogger(DemoFacilitatorController.class);

  private final FacilitatorHttpHandler handler;
  private final SettleGuard guard;
  private final FacilitatorSettings settings;

  DemoFacilitatorController(X402Facilitator facilitator, SettleGuard guard,
      FacilitatorSettings settings) {
    this.handler = new FacilitatorHttpHandler(facilitator, "");
    this.guard = guard;
    this.settings = settings;
  }

  @PostMapping("/verify")
  ResponseEntity<String> verify(@RequestBody(required = false) byte[] body) {
    return answer("verify", handler.handle("POST", "/verify", body));
  }

  @PostMapping("/settle")
  ResponseEntity<String> settle(@RequestBody(required = false) byte[] body) {
    FacilitatorHttpResponse response = handler.handle("POST", "/settle", body);
    if (response.status() == 200) {
      try {
        SettleResponse guarded = guard.apply(X402Json.read(response.body(), SettleResponse.class));
        response = new FacilitatorHttpResponse(200, X402Json.write(guarded));
      } catch (RuntimeException e) {
        LOG.error("[settle] {}", e.getMessage());
        response = new FacilitatorHttpResponse(500, "");
      }
    }
    return answer("settle", response);
  }

  @GetMapping("/supported")
  ResponseEntity<String> supported() {
    return answer("supported", handler.handle("GET", "/supported", null));
  }

  @GetMapping("/health")
  Map<String, Object> health() {
    Map<String, Object> health = new LinkedHashMap<>();
    health.put("status", "ok");
    health.put("network", settings.network());
    health.put("confirmationTimeoutMs", settings.confirmationTimeoutMs());
    health.put("acceptMempool", settings.acceptMempool());
    return health;
  }

  /** Invalid payments are protocol responses (HTTP 200), not transport errors. */
  private static ResponseEntity<String> answer(String action, FacilitatorHttpResponse response) {
    String body = response.body();
    if (response.status() == 400) {
      body = "{\"error\":\"Missing paymentPayload or paymentRequirements\"}";
    } else if (response.status() >= 500) {
      // The SDK handler already logged the cause; the caller only learns where to look.
      LOG.error("[{}] request failed", action);
      body = "{\"error\":\"Facilitator request failed; see its log.\"}";
    }
    return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
        .body(body);
  }
}
