package gg.gaming.orders.audit;

import gg.gaming.orders.common.Tracing;
import gg.gaming.orders.order.Order;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Records admin changes to orders and their outcomes (ADR-024). */
@Component
public class AuditLog {

  public static final String CANCEL_REQUESTED = "order.cancel_requested";
  public static final String CANCELLED = "order.cancelled";
  public static final String REFUND_FAILED = "order.refund_failed";

  static final String ENTITY_ORDER = "order";

  private final AuditLogRepository entries;

  public AuditLog(AuditLogRepository entries) {
    this.entries = entries;
  }

  /**
   * Writes one entry as part of the change's own transaction, so neither can be committed without
   * the other. {@code MANDATORY} makes a call from outside a transaction fail.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void record(Actor actor, String action, Order order, Map<String, Object> details) {
    entries.save(
        new AuditEntry(
            actor,
            action,
            ENTITY_ORDER,
            order.getId(),
            order.getOrderNumber(),
            details,
            Tracing.currentTraceId()));
  }
}
