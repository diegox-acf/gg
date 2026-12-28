package gg.gaming.orders.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import gg.gaming.orders.TestcontainersConfiguration;
import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.audit.AuditEntry;
import gg.gaming.orders.audit.AuditLogRepository;
import gg.gaming.orders.catalog.CatalogClient;
import gg.gaming.orders.catalog.CatalogProduct;
import gg.gaming.orders.inventory.InventoryClient;
import gg.gaming.orders.order.CreateOrderCommand;
import gg.gaming.orders.order.OrderService;
import gg.gaming.orders.outbox.OutboxEvent;
import gg.gaming.orders.outbox.OutboxRepository;
import gg.gaming.orders.payment.StripePaymentGateway;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * A checkout and a refund each pause until Stripe calls back, in a request with its own trace. What
 * that request does to the order must land in the trace that started the work (ADR-025): the outbox
 * row carries it on to Kafka and Inventory.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "orders.recovery.enabled=false")
class CheckoutTraceTest {

  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

  @Autowired private OrderService orderService;
  @Autowired private SagaOrchestrator saga;
  @Autowired private CancellationService cancellation;
  @Autowired private OutboxRepository outbox;
  @Autowired private AuditLogRepository auditLog;
  @MockitoBean private CatalogClient catalog;
  @MockitoBean private InventoryClient inventory;
  @MockitoBean private StripePaymentGateway payments;

  private record Traced<T>(String traceId, T result) {}

  @BeforeEach
  void stubCollaborators() {
    when(catalog.getProduct(anyLong()))
        .thenReturn(new CatalogProduct(7, "GPU", "GPU", 10_000, "USD"));
    when(payments.createPaymentIntent(anyLong(), anyLong(), anyString(), anyString()))
        .thenAnswer(
            call ->
                new StripePaymentGateway.PaymentIntentResult(
                    "pi_" + call.getArgument(0), "secret"));
    when(payments.createRefund(anyLong(), anyString(), anyInt()))
        .thenReturn(new StripePaymentGateway.RefundResult("re_1", "pending"));
  }

  @Test
  void aConfirmationFromTheWebhookJoinsTheCheckoutTrace() {
    Traced<Long> checkout = checkout();

    Traced<?> webhook = inNewTrace("webhook", () -> saga.confirmPayment(checkout.result()));

    assertThat(webhook.traceId()).isNotEqualTo(checkout.traceId());
    assertThat(event(checkout.result(), "OrderPlaced").getTraceId()).isEqualTo(checkout.traceId());
    OutboxEvent confirmed = event(checkout.result(), "OrderConfirmed");
    assertThat(confirmed.getTraceId()).isEqualTo(checkout.traceId());
    assertThat(confirmed.getTraceParent()).startsWith("00-" + checkout.traceId());
  }

  @Test
  void aDeclineFromTheWebhookJoinsTheCheckoutTrace() {
    Traced<Long> checkout = checkout();

    when(payments.cancelPayment(anyString())).thenReturn("canceled");

    inNewTrace("webhook", () -> saga.failPayment(checkout.result(), "pi_1", "payment_failed"));

    assertThat(event(checkout.result(), "OrderFailed").getTraceId()).isEqualTo(checkout.traceId());
  }

  @Test
  void aRefundJoinsTheTraceOfTheCancellationNotTheCheckout() {
    Traced<Long> checkout = checkout();
    long orderId = checkout.result();
    inNewTrace("webhook", () -> saga.confirmPayment(orderId));

    Traced<?> cancel =
        inNewTrace(
            "cancel",
            () -> cancellation.requestCancellation(orderId, "damaged", new Actor("admin-1", null)));
    inNewTrace("webhook", () -> cancellation.confirmRefund(orderId, "re_1"));

    assertThat(cancel.traceId()).isNotEqualTo(checkout.traceId());
    assertThat(event(orderId, "OrderCancelled").getTraceId()).isEqualTo(cancel.traceId());
    assertThat(
            auditLog.findByEntityTypeAndEntityIdAndIdLessThanOrderByIdDesc(
                "order", orderId, Long.MAX_VALUE, Pageable.ofSize(10)))
        .extracting(AuditEntry::getTraceId)
        .containsExactly(cancel.traceId(), cancel.traceId());
  }

  @Test
  void aRefundThatFailsJoinsTheTraceOfTheCancellation() {
    long orderId = checkout().result();
    inNewTrace("webhook", () -> saga.confirmPayment(orderId));
    Traced<?> cancel =
        inNewTrace(
            "cancel",
            () -> cancellation.requestCancellation(orderId, "damaged", new Actor("admin-1", null)));

    inNewTrace("webhook", () -> cancellation.failRefund(orderId, "re_1", "refund_failed"));

    assertThat(
            auditLog.findByEntityTypeAndEntityIdAndIdLessThanOrderByIdDesc(
                "order", orderId, Long.MAX_VALUE, Pageable.ofSize(10)))
        .extracting(AuditEntry::getTraceId)
        .containsExactly(cancel.traceId(), cancel.traceId());
  }

  /** Places an order and takes it to PAYING, in one trace, as POST /orders does. */
  private Traced<Long> checkout() {
    return inNewTrace(
        "checkout",
        () -> {
          long orderId =
              orderService
                  .createOrder(
                      new CreateOrderCommand(
                          "user-1",
                          UUID.randomUUID().toString(),
                          List.of(new CreateOrderCommand.Item(7, 1)),
                          new CreateOrderCommand.ShippingAddress(
                              "Jane", "1 Main St", null, "LA", "CA", "90001", "US")))
                  .getId();
          saga.begin(orderId);
          return orderId;
        });
  }

  private static Traced<?> inNewTrace(String name, Runnable work) {
    return inNewTrace(
        name,
        () -> {
          work.run();
          return null;
        });
  }

  private static <T> Traced<T> inNewTrace(String name, Supplier<T> work) {
    Span root =
        OTEL.getOpenTelemetry().getTracer("test").spanBuilder(name).setNoParent().startSpan();
    try (Scope ignored = root.makeCurrent()) {
      return new Traced<>(root.getSpanContext().getTraceId(), work.get());
    } finally {
      root.end();
    }
  }

  private OutboxEvent event(long orderId, String type) {
    return outbox.findAll().stream()
        .filter(e -> e.getAggregateId() == orderId && e.getEventType().equals(type))
        .findFirst()
        .orElseThrow();
  }
}
