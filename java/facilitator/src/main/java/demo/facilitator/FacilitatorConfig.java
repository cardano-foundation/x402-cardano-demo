package demo.facilitator;

import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.x402.spring.facilitator.CardanoFacilitatorSchemes;
import org.x402.spring.facilitator.X402FacilitatorServerProperties;

/** The demo's additions around the SDK's facilitator beans. */
@Configuration(proxyBeanMethods = false)
class FacilitatorConfig {

  static final String NETWORK = "cardano:preprod";

  @Bean
  FacilitatorSettings facilitatorSettings(X402FacilitatorServerProperties properties) {
    return new FacilitatorSettings(NETWORK,
        properties.cardano().confirmationTimeout().toMillis(), properties.cardano().acceptMempool());
  }

  @Bean
  SettleGuard settleGuard(CardanoFacilitatorSchemes schemes) {
    return new SettleGuard(schemes.backend(NETWORK), Duration.ofSeconds(15));
  }
}
