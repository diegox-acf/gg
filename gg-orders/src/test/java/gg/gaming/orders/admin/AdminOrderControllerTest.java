package gg.gaming.orders.admin;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import gg.gaming.orders.common.OrderStatus;
import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.saga.CancellationService;
import gg.gaming.orders.saga.OrderNotCancellableException;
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
    when(cancellation.requestCancellation(7L, "damaged", "admin-1"))
        .thenReturn(OrderStatus.REFUNDING);

    mockMvc
        .perform(
            post("/admin/orders/7/cancel")
                .header("X-User-Roles", "admin")
                .header("X-User-Id", "admin-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"damaged\"}"))
        .andExpect(status().isOk());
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
