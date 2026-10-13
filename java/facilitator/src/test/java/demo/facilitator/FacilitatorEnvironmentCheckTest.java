package demo.facilitator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class FacilitatorEnvironmentCheckTest {

  private static MockEnvironment env(Map<String, String> values) {
    MockEnvironment env = new MockEnvironment();
    env.setProperty("x402.facilitator-server.enabled", "true");
    values.forEach(env::setProperty);
    return env;
  }

  private static void check(MockEnvironment env) {
    new FacilitatorEnvironmentCheck().postProcessEnvironment(env, null);
  }

  @Test
  void mempoolOnlyForExactlyTrueAndAnEmptyPortFallsBack() {
    for (String value : new String[] {"1", "yes", "TRUE", "on", ""}) {
      MockEnvironment env = env(Map.of("BLOCKFROST_PROJECT_ID", "preprodX",
          "ACCEPT_MEMPOOL", value, "PORT", ""));
      check(env);
      assertThat(env.getProperty("x402.facilitator-server.cardano.accept-mempool",
          Boolean.class)).as(value).isFalse();
      assertThat(env.getProperty("PORT")).isEqualTo("4022");
    }
    MockEnvironment on = env(Map.of("BLOCKFROST_PROJECT_ID", "preprodX",
        "ACCEPT_MEMPOOL", "true", "PORT", "5000"));
    check(on);
    assertThat(on.getProperty("x402.facilitator-server.cardano.accept-mempool", Boolean.class))
        .isTrue();
    assertThat(on.getProperty("PORT")).isEqualTo("5000");
  }

  @Test
  void requiresAProjectId() {
    assertThatThrownBy(() -> check(env(Map.of())))
        .hasMessage("Set BLOCKFROST_PROJECT_ID in facilitator/.env to a preprod project ID.");
  }

  @Test
  void boundsTheConfirmationWait() {
    for (String bad : new String[] {"999", "600001", "abc", "1.5"}) {
      assertThatThrownBy(() -> check(env(Map.of("BLOCKFROST_PROJECT_ID", "preprodX",
          "CONFIRMATION_TIMEOUT_MS", bad))))
          .hasMessage("CONFIRMATION_TIMEOUT_MS must be an integer from 1000 to 600000.");
    }
    assertThatCode(() -> check(env(Map.of("BLOCKFROST_PROJECT_ID", "preprodX",
        "CONFIRMATION_TIMEOUT_MS", "100000")))).doesNotThrowAnyException();
    assertThatCode(() -> check(env(Map.of("BLOCKFROST_PROJECT_ID", "preprodX"))))
        .doesNotThrowAnyException();
  }
}
