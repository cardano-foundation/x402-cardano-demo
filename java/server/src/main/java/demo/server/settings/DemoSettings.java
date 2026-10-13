package demo.server.settings;

import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.x402.core.server.X402ResourceServer;
import org.x402.core.types.SupportedKind;
import org.x402.mechanisms.cardano.CardanoConstants;

/**
 * What the demo page configures: the two payment methods, the facilitator's confirmation range
 * and the default confirmation level.
 */
@Component
public class DemoSettings {

  public static final String NETWORK = "cardano:preprod";

  /** One payment method of the Transactions tab, as GET /demo/config lists it. */
  public record Method(String id, String path, String label, String price, String asset,
      String amount) {}

  private final X402ResourceServer x402;
  private final List<Method> methods;
  private final Integer configured;
  private volatile Integer chosen;

  DemoSettings(X402ResourceServer x402, @Value("${USDM_ASSET:}") String usdm,
      @Value("${L1_CONFIRMATIONS:}") String l1) {
    this.x402 = x402;
    this.methods = List.of(
        new Method("default", "/api/message", "ADA payment", "2 tADA", "lovelace", "2000000"),
        new Method("usdm", "/api/message-usdm", "Native token", "0.10 tUSDM",
            usdm.isBlank() ? CardanoConstants.USDM_PREPROD_ASSET : usdm.strip(), "100000"));
    this.configured = l1.isBlank() ? null : Integer.valueOf(l1.strip());
  }

  public List<Method> methods() {
    return methods;
  }

  public Method ada() {
    return methods.get(0);
  }

  public Method usdm() {
    return methods.get(1);
  }

  /** The facilitator's {@code l1Confirmations} range, or {@code null} before the first sync. */
  public int[] range() {
    SupportedKind kind = x402.getSupportedKind(2, NETWORK, "exact");
    if (kind == null) {
      return null;
    }
    Object range = kind.extra() == null ? null : kind.extra().get("l1Confirmations");
    if (range instanceof Map<?, ?> m && m.get("minimum") instanceof Number min
        && m.get("maximum") instanceof Number max) {
      return new int[] {min.intValue(), max.intValue()};
    }
    return new int[] {1, 1};
  }

  /** The default level within a range; see {@link #defaultLevel}. */
  public int level(int[] range) {
    return range == null ? 1 : defaultLevel(chosen, configured, range[0], range[1]);
  }

  /** Sets the default level chosen on the page (already checked against the range). */
  public void choose(int level) {
    chosen = level;
  }

  /** The last choice, else L1_CONFIRMATIONS, else 1, each only when inside the range. */
  public static int defaultLevel(Integer chosen, Integer configured, int min, int max) {
    if (chosen != null && chosen >= min && chosen <= max) {
      return chosen;
    }
    if (configured != null && configured >= min && configured <= max) {
      return configured;
    }
    return Math.min(Math.max(1, min), max);
  }
}
