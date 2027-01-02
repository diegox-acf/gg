package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stripe.Stripe;
import com.sun.net.httpserver.HttpServer;
import gg.gaming.orders.config.PaymentProperties;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Closing and re-reading a payment, against a local server that answers the way Stripe documents.
 */
class CancelPaymentTest {

  private final StripePaymentGateway gateway =
      new StripePaymentGateway(new PaymentProperties("sk_test_fake", "whsec_fake"));
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private HttpServer stripe;
  private String originalApiBase;
  private String originalApiKey;

  /** What the fake holds: the payment's status, and whether the cancel call breaks. */
  private volatile String status = "requires_payment_method";

  private volatile boolean cancelBreaks;

  @BeforeEach
  void startFakeStripe() throws IOException {
    stripe = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    stripe.createContext(
        "/v1/payment_intents/pi_1",
        exchange -> {
          boolean cancel = exchange.getRequestURI().getPath().endsWith("/cancel");
          requests.add(exchange.getRequestMethod() + (cancel ? " cancel" : ""));
          int code = 200;
          String body = null;
          if (cancel && cancelBreaks) {
            code = 500;
            body = "{\"error\": {\"type\": \"api_error\", \"message\": \"boom\"}}";
          } else if (cancel && !status.equals("requires_payment_method")) {
            code = 400;
            body =
                "{\"error\": {\"type\": \"invalid_request_error\","
                    + " \"code\": \"payment_intent_unexpected_state\", \"message\": \"no\"}}";
          } else if (cancel) {
            status = "canceled";
          }
          if (body == null) {
            body =
                "{\"id\": \"pi_1\", \"object\": \"payment_intent\","
                    + " \"client_secret\": \"pi_1_secret\", \"status\": \""
                    + status
                    + "\"}";
          }
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(code, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    stripe.start();
    originalApiBase = Stripe.getApiBase();
    originalApiKey = Stripe.apiKey;
    Stripe.overrideApiBase("http://localhost:" + stripe.getAddress().getPort());
    Stripe.apiKey = "sk_test_fake";
  }

  @AfterEach
  void stopFakeStripe() {
    Stripe.overrideApiBase(originalApiBase);
    Stripe.apiKey = originalApiKey;
    stripe.stop(0);
  }

  @Test
  void closesADeclinedPayment() {
    assertThat(gateway.cancelPayment("pi_1")).isEqualTo("canceled");
    assertThat(requests).contains("POST cancel");
  }

  @Test
  void closingItAgainIsHarmless() {
    gateway.cancelPayment("pi_1");

    assertThat(gateway.cancelPayment("pi_1")).isEqualTo("canceled");
  }

  @Test
  void reportsAPaymentThatAlreadyWentThrough() {
    status = "succeeded";

    assertThat(gateway.cancelPayment("pi_1")).isEqualTo("succeeded");
  }

  @Test
  void readsTheSecretOfAnExistingPayment() {
    assertThat(gateway.getClientSecret("pi_1")).isEqualTo("pi_1_secret");
    assertThat(requests).containsExactly("GET");
  }

  @Test
  void aStripeFailureIsAnUnknownOutcome() {
    cancelBreaks = true;

    assertThatThrownBy(() -> gateway.cancelPayment("pi_1"))
        .isInstanceOf(PaymentGatewayException.class);
  }
}
