package demo.smoke;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.x402.core.client.SpendControls;
import org.x402.core.client.X402Client;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.PaymentRequired;
import org.x402.core.types.SettleResponse;
import org.x402.http.HeaderCodec;
import org.x402.mechanisms.cardano.chain.BlockfrostChainBackend;
import org.x402.mechanisms.cardano.exact.client.ExactCardanoClientScheme;
import org.x402.mechanisms.cardano.signer.ClientCardanoSignerConfig;
import org.x402.mechanisms.cardano.signer.MnemonicClientCardanoSigner;

/**
 * A headless buyer for the live check: pays GET /api/message once on preprod, as the browser
 * does (flow.ts), with a funded test wallet.
 *
 * <p>Usage: {@code java -jar java/smoke/target/smoke.jar [env-file] [server-url]}. The env file
 * (default {@code ../x402/e2e/.env}) supplies CLIENT_CARDANO_MNEMONIC, BLOCKFROST_PROJECT_ID and
 * optionally BLOCKFROST_PREPROD_URL; real environment variables win. Values are never printed.
 */
public final class SmokeClient {

  private static final String NETWORK = "cardano:preprod";
  private static final Set<String> KEYS =
      Set.of("CLIENT_CARDANO_MNEMONIC", "BLOCKFROST_PROJECT_ID", "BLOCKFROST_PREPROD_URL");
  private static final int MAX_CHECKS = 10;

  private SmokeClient() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> env = env(Path.of(args.length > 0 ? args[0] : "../x402/e2e/.env"));
    String server = (args.length > 1 ? args[1] : "http://127.0.0.1:4021").replaceAll("/+$", "");
    String mnemonic = require(env, "CLIENT_CARDANO_MNEMONIC");
    BlockfrostChainBackend.Config.Builder blockfrost = BlockfrostChainBackend.Config.builder()
        .network(NETWORK).projectId(require(env, "BLOCKFROST_PROJECT_ID"));
    if (env.containsKey("BLOCKFROST_PREPROD_URL")) {
      blockfrost.baseUrl(env.get("BLOCKFROST_PREPROD_URL"));
    }
    MnemonicClientCardanoSigner wallet = new MnemonicClientCardanoSigner(
        ClientCardanoSignerConfig.builder().mnemonic(mnemonic).network(NETWORK)
            .walletProvider(new BlockfrostChainBackend(blockfrost.build())).build());
    X402Client client = new X402Client()
        .register(NETWORK, new ExactCardanoClientScheme(wallet))
        .setSpendControls(SpendControls.builder().allowedAssets(List.of(
            new SpendControls.AllowedAsset(NETWORK, "lovelace", "2000000"))).build());
    System.out.println("buyer " + wallet.getAddress());

    URI url = URI.create(server + "/api/message?requestId=" + UUID.randomUUID()
        + "&confirmations=1");
    // Longer than the server's wait: verify plus up to two settle calls.
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    HttpResponse<String> first = http.send(request(url, null),
        HttpResponse.BodyHandlers.ofString());
    System.out.println("01 GET " + url + " -> " + first.statusCode());
    if (first.statusCode() != 402) {
      throw new IllegalStateException("expected a 402 offer");
    }
    PaymentRequired required = HeaderCodec.decodePaymentRequired(
        first.headers().firstValue("PAYMENT-REQUIRED").orElseThrow());
    PaymentPayload payment = client.createPaymentPayload(required);
    String signature = HeaderCodec.encodePaymentSignature(payment);
    System.out.println("03 signed; nonce " + payment.payload().get("nonce"));

    // A pending settlement is checked again with the same URL and signed bytes; never re-signed.
    for (int check = 0; check <= MAX_CHECKS; check++) {
      HttpResponse<String> paid = http.send(request(url, signature),
          HttpResponse.BodyHandlers.ofString());
      SettleResponse receipt = paid.headers().firstValue("PAYMENT-RESPONSE")
          .map(HeaderCodec::decodePaymentResponse).orElse(null);
      System.out.println("04 paid request -> " + paid.statusCode() + (receipt == null ? ""
          : " receipt success=" + receipt.success() + " tx=" + receipt.transaction()
              + (receipt.errorReason() == null ? "" : " reason=" + receipt.errorReason())));
      if (paid.statusCode() == 200 && receipt != null && receipt.success()) {
        System.out.println("05 " + paid.body());
        return;
      }
      if (receipt == null || !SettleResponse.SETTLEMENT_PENDING.equals(receipt.errorReason())) {
        System.out.println("   body " + paid.body());
        throw new IllegalStateException("payment did not settle");
      }
      Thread.sleep(10_000);
    }
    throw new IllegalStateException("still pending after " + MAX_CHECKS + " checks");
  }

  private static HttpRequest request(URI url, String signature) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(420))
        .GET();
    if (signature != null) {
      builder.header("PAYMENT-SIGNATURE", signature);
    }
    return builder.build();
  }

  private static String require(Map<String, String> env, String key) {
    String value = env.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(key + " is not set");
    }
    return value;
  }

  /** Only the three keys this client needs; nothing is printed. */
  private static Map<String, String> env(Path file) throws IOException {
    Map<String, String> values = new HashMap<>();
    if (Files.exists(file)) {
      for (String line : Files.readAllLines(file)) {
        int eq = line.indexOf('=');
        if (eq <= 0 || line.stripLeading().startsWith("#")) {
          continue;
        }
        String key = line.substring(0, eq).strip();
        if (KEYS.contains(key)) {
          String value = line.substring(eq + 1).strip();
          if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
              || value.startsWith("'") && value.endsWith("'"))) {
            value = value.substring(1, value.length() - 1);
          }
          values.put(key, value);
        }
      }
    }
    for (String key : KEYS) {
      String real = System.getenv(key);
      if (real != null && !real.isBlank()) {
        values.put(key, real);
      }
    }
    return values;
  }
}
