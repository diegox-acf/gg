package gg.gaming.orders.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.OrderNotFoundException;
import gg.gaming.orders.payment.RefundRejectedException;
import gg.gaming.orders.saga.CancellationService;
import gg.gaming.orders.saga.OrderNotCancellableException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code POST /admin/orders/{id}/cancel}: the admin-role guard (shared with the read API, not
 * re-tested here beyond the 403 case) plus request validation and status mapping. {@link
 * AdminOrderService} and {@link CancellationService} are mocked — this is a controller/exception
 * -mapping slice, not a saga test (see {@code CancellationServiceTest} for that).
 */
@WebMvcTest(AdminOrderController.class)
class AdminOrderControllerTest {

  private static final Actor ADMIN = new Actor("admin-1", "admin@example.com");

  @Autowired private MockMvc mockMvc;
  @MockitoBean private AdminOrderService admin;
  @MockitoBean private CancellationService cancellation;

  @Test
  void cancellingAConfirmedOrderReturns200() throws Exception {
    // Reason is sent with surrounding whitespace so the controller's .trim() is genuinely
    // exercised: the stub only matches the trimmed value, so an un-trimmed forward would leave
    // the mock unstubbed (returns null) and fail the verify() below.
    when(cancellation.requestCancellation(7L, "damaged", ADMIN)).thenReturn(OrderStatus.REFUNDING);
    when(admin.getOrderSummary(7L))
        .thenReturn(
            new OrderSummaryResponse(
                7L, "GMR-2026-00007", "admin-1", "REFUNDING", 22_599, "USD", Instant.now(), null));

    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .header("X-User-Email", "admin@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"  damaged  \"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REFUNDING"));

    verify(cancellation).requestCancellation(7L, "damaged", ADMIN);
  }

  @Test
  void cancellingWithoutTheAdminRoleReturns403() throws Exception {
    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Id", "someone")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"damaged\"}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void cancellingWithoutSayingWhoReturns400() throws Exception {
    var request =
        post("/admin/orders/7/cancel")
            .header("X-User-Roles", "admin")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\":\"damaged\"}");

    mockMvc
        .perform(request)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("missing required header: X-User-Id"));
    mockMvc // what the BFF sends for a session without a user id
        .perform(request.header("X-User-Id", ""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("missing required header: X-User-Id"));
    verifyNoInteractions(cancellation);
  }

  @Test
  void aBlankReasonReturns400() throws Exception {
    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"  \"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void cancellingANonConfirmedOrderReturns409() throws Exception {
    when(cancellation.requestCancellation(anyLong(), anyString(), any()))
        .thenThrow(new OrderNotCancellableException(7L, OrderStatus.PAYING));

    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"damaged\"}"))
        .andExpect(status().isConflict());
  }

  @Test
  void cancellingAnUnknownOrderReturns404() throws Exception {
    when(cancellation.requestCancellation(anyLong(), anyString(), any()))
        .thenThrow(new OrderNotFoundException(404L));

    mockMvc
        .perform(
            post("/admin/orders/404/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"damaged\"}"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aRejectedRefundReturns502() throws Exception {
    when(cancellation.requestCancellation(anyLong(), anyString(), any()))
        .thenThrow(new RefundRejectedException("stripe createRefund failed: bad request", null));

    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"damaged\"}"))
        .andExpect(status().isBadGateway());
  }
}
