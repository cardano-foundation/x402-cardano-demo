package demo.server.config;

import demo.server.settings.DemoSettings;
import demo.server.settings.DemoSettings.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.util.UriComponentsBuilder;
import org.x402.core.types.AssetAmount;
import org.x402.spring.X402DynamicPrice;

/**
 * The prices of the two offers, referenced from application.yml by {@code price-ref}. The
 * request picks its confirmation level ({@code ?confirmations=N}), so a paid retry keeps its
 * level even if someone changes the default meanwhile.
 */
@Configuration(proxyBeanMethods = false)
class PriceConfig {

  @Bean
  X402DynamicPrice adaPrice(DemoSettings settings) {
    return request -> price(settings, settings.ada(), request.url());
  }

  @Bean
  X402DynamicPrice usdmPrice(DemoSettings settings) {
    return request -> price(settings, settings.usdm(), request.url());
  }

  private static AssetAmount price(DemoSettings settings, Method method, String url) {
    int[] range = settings.range();
    String requested = UriComponentsBuilder.fromUriString(url).build().getQueryParams()
        .getFirst("confirmations");
    int level = requested != null ? Integer.parseInt(requested) : settings.level(range);
    if (range == null || level < range[0] || level > range[1]) {
      throw new IllegalArgumentException("unsupported confirmation level " + level);
    }
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("assetTransferMethod", "default");
    extra.put("areFeesSponsored", false);
    extra.put("confirmationPolicy", Map.of("l1Confirmations", level));
    return new AssetAmount(method.asset(), method.amount(), extra);
  }
}
