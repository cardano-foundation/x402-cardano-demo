package demo.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** A facilitator on 127.0.0.1 for the server tests; shared by every test context. */
final class StubFacilitator {

  static final StubFacilitator INSTANCE = new StubFacilitator();
  static final String SUPPORTED = "{\"kinds\":[{\"x402Version\":2,\"scheme\":\"exact\","
      + "\"network\":\"cardano:preprod\",\"extra\":{\"assetTransferMethods\":[\"default\"],"
      + "\"areFeesSponsored\":false,\"l1Confirmations\":{\"minimum\":0,\"maximum\":20}}}],"
      + "\"extensions\":[],\"signers\":{}}";

  private static final ObjectMapper JSON = new ObjectMapper();

  final AtomicInteger verifies = new AtomicInteger();
  final AtomicInteger settles = new AtomicInteger();
  /** Answers /verify from the request body; default: valid. */
  final AtomicReference<Function<JsonNode, String>> verify = new AtomicReference<>();
  /** Answers /settle from the request body; default: success. */
  final AtomicReference<Function<JsonNode, String>> settle = new AtomicReference<>();
  private final HttpServer server;

  private StubFacilitator() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext("/supported", exchange -> send(exchange, SUPPORTED));
    server.createContext("/verify", exchange -> {
      verifies.incrementAndGet();
      send(exchange, verify.get().apply(body(exchange)));
    });
    server.createContext("/settle", exchange -> {
      settles.incrementAndGet();
      send(exchange, settle.get().apply(body(exchange)));
    });
    server.start();
    reset();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void reset() {
    verifies.set(0);
    settles.set(0);
    verify.set(request -> "{\"isValid\":true,\"payer\":\"addr_test1payer\"}");
    settle.set(request -> success(transaction(request)));
  }

  static String transaction(JsonNode request) {
    String tx = request.path("paymentPayload").path("payload").path("transaction").asText();
    return org.x402.mechanisms.cardano.CardanoTransactionDecoder.decode(tx).txHash();
  }

  static String success(String tx) {
    return "{\"success\":true,\"payer\":\"addr_test1payer\",\"transaction\":\"" + tx
        + "\",\"network\":\"cardano:preprod\"}";
  }

  static String failure(String tx, String reason, String status) {
    return "{\"success\":false,\"errorReason\":\"" + reason + "\",\"payer\":\"addr_test1payer\","
        + "\"transaction\":\"" + tx + "\",\"network\":\"cardano:preprod\",\"extra\":{\"status\":\""
        + status + "\"}}";
  }

  private static JsonNode body(HttpExchange exchange) throws IOException {
    return JSON.readTree(exchange.getRequestBody().readAllBytes());
  }

  private static void send(HttpExchange exchange, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
