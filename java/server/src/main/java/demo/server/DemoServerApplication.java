package demo.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The Java variant of server/. The x402 part is application.yml (where to get paid, the two
 * offers) plus {@code @X402Payment} on two controller methods (controller/MessageController).
 */
@SpringBootApplication
public class DemoServerApplication {

  public static void main(String[] args) {
    SpringApplication.run(DemoServerApplication.class, args);
  }
}
