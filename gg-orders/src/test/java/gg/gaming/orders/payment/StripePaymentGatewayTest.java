package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StripePaymentGatewayTest {

  @Test
  void refundIdempotencyKeyIsDerivedFromTheOrderId() {
    assertThat(StripePaymentGateway.refundIdempotencyKey(42L)).isEqualTo("order-42-refund");
  }
}
