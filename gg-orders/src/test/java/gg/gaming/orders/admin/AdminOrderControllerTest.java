package gg.gaming.orders.admin;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.order.OrderNotFoundException;
import gg.gaming.orders.payment.PaymentGatewayException;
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

  @Autowired private MockMvc mockMvc;
  @MockitoBean private AdminOrderService admin;
  @MockitoBean private CancellationService cancellation;

  @Test
  void cancellingAConfirmedOrderReturns200() throws Exception {
    // Reason is sent with surrounding whitespace so the controller's .trim() is genuinely
    // exercised: the stub only matches the trimmed value, so an un-trimmed forward would leave
    // the mock unstubbed (returns null) and fail the verify() below.
    when(cancellation.requestCancellation(7L, "damaged", "admin-1"))
        .thenReturn(OrderStatus.REFUNDING);
    when(admin.getOrderSummary(7L))
        .thenReturn(
            new OrderSummaryResponse(
                7L, "GMR-2026-00007", "admin-1", "REFUNDING", 22_599, "USD", Instant.now()));

    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"  damaged  \"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REFUNDING"));

    verify(cancellation).requestCancellation(7L, "damaged", "admin-1");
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
    when(cancellation.requestCancellation(anyLong(), anyString(), anyString()))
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
    when(cancellation.requestCancellation(anyLong(), anyString(), anyString()))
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
  void aRefundGatewayFailureReturns502() throws Exception {
    when(cancellation.requestCancellation(anyLong(), anyString(), anyString()))
        .thenThrow(new PaymentGatewayException("stripe createRefund failed: network error", null));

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
