package demo.server.controller;

import demo.server.settings.DemoSettings;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** GET /health and the page's settings, GET/POST /demo/config. */
@RestController
class DemoConfigController {

  private final DemoSettings settings;

  DemoConfigController(DemoSettings settings) {
    this.settings = settings;
  }

  @GetMapping("/health")
  Map<String, String> health() {
    return Map.of("status", "ok", "network", DemoSettings.NETWORK);
  }

  @GetMapping("/demo/config")
  ResponseEntity<?> config() {
    int[] range = settings.range();
    if (range == null) {
      return ResponseEntity.status(503).body(Map.of("error", "The facilitator is not ready yet."));
    }
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("l1Confirmations", settings.level(range));
    config.put("facilitator", Map.of("l1Confirmations",
        Map.of("minimum", range[0], "maximum", range[1])));
    config.put("methods", settings.methods());
    return ResponseEntity.ok(config);
  }

  @PostMapping("/demo/config")
  ResponseEntity<?> update(@RequestBody Map<String, Object> body) {
    int[] range = settings.range();
    Object value = body.get("l1Confirmations");
    if (range == null || body.size() != 1 || !(value instanceof Number n)
        || n.doubleValue() != Math.rint(n.doubleValue())
        || n.intValue() < range[0] || n.intValue() > range[1]) {
      return ResponseEntity.badRequest().body(Map.of("error", range == null
          ? "The facilitator is not ready yet."
          : "Choose an integer confirmation level from " + range[0] + " to " + range[1] + "."));
    }
    settings.choose(n.intValue());
    return config();
  }
}
