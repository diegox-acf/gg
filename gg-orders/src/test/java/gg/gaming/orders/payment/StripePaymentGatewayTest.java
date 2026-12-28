package gg.gaming.orders.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.PermissionException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class StripePaymentGatewayTest {

  @Test
  void refundIdempotencyKeyIsDerivedFromTheOrderIdAndAttempt() {
    assertThat(StripePaymentGateway.refundIdempotencyKey(42L, 1)).isEqualTo("order-42-refund-1");
    assertThat(StripePaymentGateway.refundIdempotencyKey(42L, 2)).isEqualTo("order-42-refund-2");
  }

  static Stream<StripeException> refusals() {
    return Stream.of(
        new InvalidRequestException("bad", null, "req_1", "charge_disputed", 400, null),
        new InvalidRequestException("missing", null, "req_1", "resource_missing", 404, null),
        new AuthenticationException("bad key", "req_1", null, 401),
        new PermissionException("not allowed", "req_1", null, 403));
  }

  @ParameterizedTest
  @MethodSource("refusals")
  void anErrorProvingNoRefundWasCreatedIsARejection(StripeException e) {
    assertThat(StripePaymentGateway.refundFailure(e))
        .isInstanceOf(RefundRejectedException.class)
        .hasCause(e);
  }

  static Stream<StripeException> unknownOutcomes() {
    return Stream.of(
        new ApiConnectionException("read timed out"),
        new ApiException("server error", "req_1", null, 500, null),
        new ApiException("still in flight", "req_1", null, 409, null),
        new IdempotencyException("key in use", "req_1", "idempotency_key_in_use", 409),
        new RateLimitException("slow down", null, "req_1", null, 429, null));
  }

  @ParameterizedTest
  @MethodSource("unknownOutcomes")
  void anErrorThatCouldHideACreatedRefundIsNotARejection(StripeException e) {
    assertThat(StripePaymentGateway.refundFailure(e))
        .isExactlyInstanceOf(PaymentGatewayException.class)
        .hasCause(e);
  }

  @Test
  void findsOnlyTheRefundCreatedByTheGivenAttempt() {
    Refund fromDashboard = refund("re_dashboard", "succeeded", Map.of());
    Refund noMetadata = refund("re_bare", "succeeded", null);
    Refund first = refund("re_1", "failed", Map.of("refund_attempt", "1"));
    Refund second = refund("re_2", "pending", Map.of("refund_attempt", "2"));
    List<Refund> refunds = List.of(fromDashboard, noMetadata, first, second);

    assertThat(StripePaymentGateway.refundForAttempt(refunds, 2))
        .contains(new StripePaymentGateway.RefundResult("re_2", "pending"));
    assertThat(StripePaymentGateway.refundForAttempt(refunds, 3)).isEmpty();
  }

  private static Refund refund(String id, String status, Map<String, String> metadata) {
    Refund refund = new Refund();
    refund.setId(id);
    refund.setStatus(status);
    refund.setMetadata(metadata);
    return refund;
  }
}
