package gg.gaming.orders.admin;

import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.saga.CancellationService;
import jakarta.validation.Valid;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin (store-operator) read API. Mounted under {@code /admin/**}, which the {@link
 * AdminAccessInterceptor} guards by requiring the {@code admin} role (forwarded by the BFF as
 * {@code X-User-Roles}). See ADR-022.
 */
@RestController
@RequestMapping("/admin/orders")
class AdminOrderController {

  private static final int MAX_PAGE_SIZE = 100;

  private final AdminOrderService admin;
  private final CancellationService cancellation;

  AdminOrderController(AdminOrderService admin, CancellationService cancellation) {
    this.admin = admin;
    this.cancellation = cancellation;
  }

  /** Paginated, newest-first order list with optional status + created-at-range filters. */
  @GetMapping
  PageResponse<OrderSummaryResponse> list(
      @RequestParam(value = "status", required = false) String status,
      @RequestParam(value = "from", required = false) String from,
      @RequestParam(value = "to", required = false) String to,
      @RequestParam(value = "page", defaultValue = "0") int page,
      @RequestParam(value = "size", defaultValue = "20") int size) {
    OrderStatus statusFilter = parseStatus(status);
    Instant fromTs = parseInstant("from", from);
    Instant toTs = parseInstant("to", to);
    int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    int safePage = Math.max(page, 0);
    Pageable pageable =
        PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
    return admin.listOrders(statusFilter, fromTs, toTs, pageable);
  }

  /** Dashboard metrics: counts by status, confirmed revenue, orders today (UTC). */
  @GetMapping("/stats")
  OrderStatsResponse stats() {
    return admin.stats(Instant.now().truncatedTo(ChronoUnit.DAYS));
  }

  /**
   * Cancels a CONFIRMED order: refunds the customer in full and returns the stock (ADR-023).
   * Idempotent — an order already REFUNDING or CANCELLED is returned unchanged. Rejected without an
   * {@code X-User-Id}: a cancellation nobody can be named for must not happen (ADR-024).
   */
  @PostMapping("/{id}/cancel")
  OrderSummaryResponse cancel(
      @PathVariable long id,
      @Valid @RequestBody CancelOrderRequest request,
      @RequestHeader("X-User-Id") String userId,
      @RequestHeader(value = "X-User-Email", required = false) String email) {
    if (userId.isBlank()) {
      throw new InvalidAdminQueryException("missing required header: X-User-Id");
    }
    Actor actor = new Actor(userId.trim(), email == null || email.isBlank() ? null : email.trim());
    cancellation.requestCancellation(id, request.reason().trim(), actor);
    return admin.getOrderSummary(id);
  }

  private static OrderStatus parseStatus(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return OrderStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new InvalidAdminQueryException("invalid status: " + raw);
    }
  }

  private static Instant parseInstant(String field, String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(raw.trim());
    } catch (Exception e) {
      throw new InvalidAdminQueryException("invalid " + field + " timestamp (expected ISO-8601)");
    }
  }
}
