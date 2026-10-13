package demo.server;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Boots the real server against {@link StubFacilitator}. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "SERVER_CARDANO_ADDRESS=" + ServerTestSupport.PAY_TO)
abstract class ServerTestSupport {

  static final String PAY_TO = "addr_test1qp7573my7h0fyj9cd2fwrws5v6ep0e6urpx007pz0pjnmakny46m3v"
      + "mfawqwv3m48dv2s6eysht6tjfdk48lrzrkmj5qpmyq7l";
  static final StubFacilitator FACILITATOR = StubFacilitator.INSTANCE;
  static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(5)).build();

  @DynamicPropertySource
  static void facilitator(DynamicPropertyRegistry registry) {
    // The whole x402.facilitators[0] entry in one source (Spring binds a list from one source).
    registry.add("x402.facilitators[0].url", FACILITATOR::url);
    registry.add("x402.facilitators[0].timeout", () -> "20s");
    registry.add("x402.facilitators[0].verify-timeout", () -> "20s");
  }

  @LocalServerPort int port;

  @BeforeEach
  void resetShared() {
    FACILITATOR.reset();
    postConfig("{\"l1Confirmations\":1}");
  }

  HttpResponse<String> postConfig(String json) {
    return send(HttpRequest.newBuilder(URI.create(url("/demo/config")))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json)).build());
  }

  String url(String pathAndQuery) {
    return "http://127.0.0.1:" + port + pathAndQuery;
  }

  HttpResponse<String> get(String pathAndQuery, String... headers) {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url(pathAndQuery))).GET();
    if (headers.length > 0) {
      request.headers(headers);
    }
    return send(request.build());
  }

  HttpResponse<String> send(HttpRequest request) {
    try {
      return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
