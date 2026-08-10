package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StripePaymentGatewayTest {

  @Test
  void refundIdempotencyKeyIsDerivedFromTheOrderIdAndAttempt() {
    assertThat(StripePaymentGateway.refundIdempotencyKey(42L, 1)).isEqualTo("order-42-refund-1");
    assertThat(StripePaymentGateway.refundIdempotencyKey(42L, 2)).isEqualTo("order-42-refund-2");
  }
}
