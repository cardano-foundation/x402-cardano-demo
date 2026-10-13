package demo.server.config;

import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * CORS as a servlet filter ahead of the x402 filter, so the browser can read the 402 and the
 * receipt headers. (Spring MVC's own CORS support runs after the x402 filter.)
 */
@Configuration(proxyBeanMethods = false)
class CorsConfig {

  @Bean
  FilterRegistrationBean<CorsFilter> corsFilter() {
    CorsConfiguration cors = new CorsConfiguration();
    cors.addAllowedOriginPattern("*");
    cors.addAllowedMethod("*");
    cors.setAllowedHeaders(List.of("Content-Type", "PAYMENT-SIGNATURE"));
    cors.setExposedHeaders(List.of("PAYMENT-REQUIRED", "PAYMENT-RESPONSE"));
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", cors);
    FilterRegistrationBean<CorsFilter> filter = new FilterRegistrationBean<>(new CorsFilter(source));
    filter.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return filter;
  }
}
