package demo.server.controller;

import demo.server.payment.PaymentBinding;
import demo.server.settings.DemoSettings;
import demo.server.settings.DemoSettings.Method;
import java.time.Instant;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.x402.http.HeaderCodec;
import org.x402.spring.annotation.X402Payment;

/**
 * The two paid routes. {@code @X402Payment} names the offer in application.yml; a method runs
 * only once the payment is verified, and its response is held back until settlement succeeds.
 */
@RestController
class MessageController {

  private final PaymentBinding payments;
  private final DemoSettings settings;

  MessageController(PaymentBinding payments, DemoSettings settings) {
    this.payments = payments;
    this.settings = settings;
  }

  @GetMapping("/api/message")
  @X402Payment("message")
  Object message(@RequestHeader("PAYMENT-SIGNATURE") String signature,
      @RequestParam(required = false) String requestId) {
    return body(settings.ada(), signature, requestId);
  }

  @GetMapping("/api/message-usdm")
  @X402Payment("message-usdm")
  Object messageUsdm(@RequestHeader("PAYMENT-SIGNATURE") String signature,
      @RequestParam(required = false) String requestId) {
    return body(settings.usdm(), signature, requestId);
  }

  /** A resumed request gets the original body. */
  private Object body(Method method, String signature, String requestId) {
    String tx = PaymentBinding.txHash(HeaderCodec.decodePaymentSignature(signature));
    return payments.result(tx, () -> Map.of(
        "message", "Hello from x402 on Cardano! This message was paid for with "
            + method.price() + ".",
        "paidAt", Instant.now().toString(),
        "operationId", requestId != null && !requestId.isEmpty() ? requestId : tx));
  }
}
