package demo.facilitator;

import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/** Refuses to start with the TS facilitator's messages, after facilitator/.env is imported. */
public class FacilitatorEnvironmentCheck implements EnvironmentPostProcessor, Ordered {

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
    if (!env.getProperty("x402.facilitator-server.enabled", Boolean.class, false)) {
      return;
    }
    Map<String, Object> derived = new HashMap<>();
    // TS: process.env.ACCEPT_MEMPOOL === "true"; Spring's binder would also accept 1/yes/on.
    derived.put("x402.facilitator-server.cardano.accept-mempool",
        "true".equals(env.getProperty("ACCEPT_MEMPOOL")));
    // TS: Number(process.env.PORT ?? 4022); an empty PORT= would leave Spring on 8080.
    if (env.getProperty("PORT", "").isBlank()) {
      derived.put("PORT", "4022");
    }
    env.getPropertySources().addFirst(new MapPropertySource("demoFacilitatorEnv", derived));
    String projectId = env.getProperty("BLOCKFROST_PROJECT_ID", "").strip();
    if (projectId.isEmpty()) {
      throw new IllegalStateException(
          "Set BLOCKFROST_PROJECT_ID in facilitator/.env to a preprod project ID.");
    }
    String raw = env.getProperty("CONFIRMATION_TIMEOUT_MS", "75000").strip();
    long timeout;
    try {
      timeout = Long.parseLong(raw);
    } catch (NumberFormatException e) {
      timeout = -1;
    }
    if (timeout < 1_000 || timeout > 600_000) {
      throw new IllegalStateException(
          "CONFIRMATION_TIMEOUT_MS must be an integer from 1000 to 600000.");
    }
  }

  @Override
  public int getOrder() {
    return ConfigDataEnvironmentPostProcessor.ORDER + 1;
  }
}
