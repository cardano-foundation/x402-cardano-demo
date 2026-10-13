package demo.facilitator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The Java variant of facilitator/: the SDK's Cardano facilitator, configured in application.yml
 * from facilitator/.env. It never holds keys; Blockfrost reads the chain and broadcasts.
 */
@SpringBootApplication
public class FacilitatorApplication {

  public static void main(String[] args) {
    SpringApplication.run(FacilitatorApplication.class, args);
  }
}
