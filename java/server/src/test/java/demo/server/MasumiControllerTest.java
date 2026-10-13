package demo.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import demo.server.controller.MasumiController;
import org.x402.core.client.X402Client;

/** The Masumi tab's /masumi/* calls reach the agent on fixed paths only. */
class MasumiControllerTest extends ServerTestSupport {

  static final String HASH = "ab".repeat(32);
  static final AtomicReference<String> SIGNATURE = new AtomicReference<>();
  static final AtomicReference<String> BODY = new AtomicReference<>();
  static final AtomicReference<String> LAST_PATH = new AtomicReference<>();
  static final java.util.concurrent.atomic.AtomicBoolean SLOW =
      new java.util.concurrent.atomic.AtomicBoolean();
  static final AtomicReference<String> CONFIG = new AtomicReference<>("{\"offers\":[]}");
  static final HttpServer AGENT = agent();

  private static HttpServer agent() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/availability", exchange -> {
        if (SLOW.get()) {
          try {
            Thread.sleep(2_000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
        send(exchange, 200, "{\"available\":true}", null);
      });
      server.createContext("/demo/config", exchange -> send(exchange, 200, CONFIG.get(), null));
      server.createContext("/x402/start_job", exchange -> {
        LAST_PATH.set(exchange.getRequestURI().getRawPath());
        SIGNATURE.set(exchange.getRequestHeaders().getFirst("PAYMENT-SIGNATURE"));
        BODY.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        send(exchange, 402, "{}", "offer-" + exchange.getRequestURI().getPath());
      });
      server.createContext("/jobs/by-tx/", exchange -> send(exchange, 200,
          "{\"path\":\"" + exchange.getRequestURI().getPath() + "\"}", null));
      server.start();
      return server;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void send(HttpExchange exchange, int status, String json, String required)
      throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("X-Internal", "not relayed");
    if (required != null) {
      exchange.getResponseHeaders().set("PAYMENT-REQUIRED", required);
    }
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  @DynamicPropertySource
  static void agentUrl(DynamicPropertyRegistry registry) {
    registry.add("MASUMI_AGENT_URL", () -> "http://127.0.0.1:" + AGENT.getAddress().getPort());
  }

  @Autowired ApplicationContext context;

  private HttpResponse<String> post(String path, String contentType, String body,
      String signature) {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url(path)))
        .header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body));
    if (signature != null) {
      request.header("PAYMENT-SIGNATURE", signature);
    }
    return send(request.build());
  }

  @Test
  void relaysTheAgentsAnswers() {
    HttpResponse<String> availability = get("/masumi/availability");
    assertThat(availability.statusCode()).isEqualTo(200);
    assertThat(availability.body()).isEqualTo("{\"available\":true}");
    assertThat(availability.headers().firstValue("X-Internal")).isEmpty();

    assertThat(get("/masumi/jobs/by-tx/" + HASH).body())
        .isEqualTo("{\"path\":\"/jobs/by-tx/" + HASH + "\"}");
    assertThat(get("/masumi/jobs/by-tx/xyz").statusCode()).isEqualTo(404);
  }

  @Test
  void configIsTheAgentsConfig() {
    assertThat(get("/masumi/config").body()).isEqualTo("{\"offers\":[]}");
  }

  @Test
  void forwardsThePaidJobWithItsSignature() {
    HttpResponse<String> response = post("/masumi/x402/start_job/ada", "application/json",
        "{ \"input\" : \"hello\" }", "sig-123");
    assertThat(response.statusCode()).isEqualTo(402);
    assertThat(response.headers().firstValue("PAYMENT-REQUIRED"))
        .contains("offer-/x402/start_job/ada");
    assertThat(SIGNATURE.get()).isEqualTo("sig-123");
    assertThat(BODY.get()).isEqualTo("{ \"input\" : \"hello\" }");
  }

  @Test
  void pathVariantsStillForwardTheFixedPath() {
    post("/masumi/x402/start_job;x", "application/json", "{}", null);
    assertThat(LAST_PATH.get()).isEqualTo("/x402/start_job");
  }

  @Test
  void anUnreachableAgentIsA502() throws IOException {
    int closed;
    try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    MasumiController forwarder = new MasumiController("http://127.0.0.1:" + closed,
        java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2));
    org.springframework.http.ResponseEntity<byte[]> response = forwarder.availability();
    assertThat(response.getStatusCode().value()).isEqualTo(502);
    assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).isEqualTo(
        "{\"error\":\"The Masumi agent is not reachable at http://127.0.0.1:" + closed
            + ". Start it with npm run agent in masumi/.\"}");
  }

  @Test
  void aSlowAgentIsA504() {
    SLOW.set(true);
    try {
      MasumiController forwarder = new MasumiController(
          "http://127.0.0.1:" + AGENT.getAddress().getPort(), java.time.Duration.ofMillis(300),
          java.time.Duration.ofMillis(300));
      org.springframework.http.ResponseEntity<byte[]> response = forwarder.availability();
      assertThat(response.getStatusCode().value()).isEqualTo(504);
      assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
          .isEqualTo("{\"error\":\"The agent did not answer in time.\"}");
    } finally {
      SLOW.set(false);
    }
  }

  @Test
  void neverPaysTheAgentItself() {
    // The forwarder relays the agent's 402; an x402 client bean could pay it with a server key.
    assertThat(context.getBeansOfType(X402Client.class)).isEmpty();
  }
}
