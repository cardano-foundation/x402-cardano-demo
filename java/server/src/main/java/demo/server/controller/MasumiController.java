package demo.server.controller;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.x402.core.json.X402Json;

/**
 * The Masumi tab's calls, forwarded to the Masumi agent (masumi/) on fixed paths. The agent is
 * the seller with its own facilitator; this server only relays, with a plain JDK client so
 * nothing here ever pays the agent's 402 itself.
 */
@RestController
@RequestMapping("/masumi")
public class MasumiController {

  private final String agent;
  private final Duration getTimeout;
  private final Duration payTimeout;
  private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(5)).build();

  public MasumiController(@Value("${MASUMI_AGENT_URL:http://127.0.0.1:8787}") String agent,
      @Value("${demo.masumi.get-timeout:15s}") Duration getTimeout,
      @Value("${demo.masumi.pay-timeout:300s}") Duration payTimeout) {
    this.agent = (agent.isBlank() ? "http://127.0.0.1:8787" : agent.strip()).replaceAll("/+$", "");
    this.getTimeout = getTimeout;
    this.payTimeout = payTimeout;
  }

  @GetMapping("/availability")
  public ResponseEntity<byte[]> availability() {
    return forward("/availability", null, null);
  }

  /** The agent's offers; the page reads a missing "sokosumi" as unavailable. */
  @GetMapping("/config")
  ResponseEntity<byte[]> config() {
    return forward("/demo/config", null, null);
  }

  @PostMapping("/x402/start_job")
  ResponseEntity<byte[]> startJob(@RequestBody byte[] body,
      @RequestHeader(name = "PAYMENT-SIGNATURE", required = false) String signature) {
    return forward("/x402/start_job", body, signature);
  }

  @PostMapping("/x402/start_job/ada")
  ResponseEntity<byte[]> startJobAda(@RequestBody byte[] body,
      @RequestHeader(name = "PAYMENT-SIGNATURE", required = false) String signature) {
    return forward("/x402/start_job/ada", body, signature);
  }

  @GetMapping("/jobs/by-tx/{hash:[0-9a-f]{64}}")
  ResponseEntity<byte[]> job(@PathVariable String hash) {
    return forward("/jobs/by-tx/" + hash, null, null);
  }

  private ResponseEntity<byte[]> forward(String path, byte[] json, String signature) {
    Duration timeout = signature != null ? payTimeout : getTimeout;
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(agent + path)).timeout(timeout);
    if (json == null) {
      request.GET();
    } else {
      request.header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofByteArray(json));
      if (signature != null) {
        request.header("PAYMENT-SIGNATURE", signature);
      }
    }
    try {
      // The deadline covers the whole answer, body included.
      HttpResponse<byte[]> upstream = http.sendAsync(request.build(),
          HttpResponse.BodyHandlers.ofByteArray()).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      ResponseEntity.BodyBuilder relay = ResponseEntity.status(upstream.statusCode());
      for (String name : new String[] {"Content-Type", "PAYMENT-REQUIRED", "PAYMENT-RESPONSE"}) {
        upstream.headers().firstValue(name).ifPresent(value -> relay.header(name, value));
      }
      return relay.body(upstream.body());
    } catch (TimeoutException | ExecutionException e) {
      if (e instanceof ExecutionException && !(e.getCause() instanceof HttpTimeoutException)) {
        return error(502, "The Masumi agent is not reachable at " + agent
            + ". Start it with npm run agent in masumi/.");
      }
      // The payment may already be on chain: say where to look, never retry.
      return error(504, signature != null
          ? "The agent did not answer the paid request in time. The payment may still settle; "
              + "follow it at /masumi/jobs/by-tx/<lock tx hash>."
          : "The agent did not answer in time.");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return error(502, "Interrupted.");
    }
  }

  private static ResponseEntity<byte[]> error(int status, String message) {
    return ResponseEntity.status(status).header("Content-Type", "application/json")
        .body(X402Json.write(Map.of("error", message)).getBytes(StandardCharsets.UTF_8));
  }
}
