package gg.gaming.orders.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import gg.gaming.orders.TestcontainersConfiguration;
import gg.gaming.orders.audit.Actor;
import gg.gaming.orders.audit.AuditLog;
import gg.gaming.orders.order.Order;
import gg.gaming.orders.order.OrderRepository;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The audit log (ADR-024) against real Postgres: what is stored, and what the API returns. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "orders.recovery.enabled=false")
@AutoConfigureMockMvc
class AdminAuditApiIntegrationTest {

  private static final Actor ADMIN = new Actor("admin-1", "admin@example.com");

  @Autowired private MockMvc mvc;
  @Autowired private AuditLog audit;
  @Autowired private OrderRepository orders;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager txManager;

  private TransactionTemplate tx;
  private Order order;

  @BeforeEach
  void setUp() {
    tx = new TransactionTemplate(txManager);
    String unique = UUID.randomUUID().toString();
    order = new Order("GMR-2026-" + unique.substring(0, 5), "user-x", unique, "USD");
    order.setShippingAddress("Jane", "1 Main St", null, "LA", "CA", "90001", "US");
    order.setAmounts(20_000, 1_600, 999);
    order = orders.save(order);
  }

  @Test
  void returnsAnOrdersHistoryNewestFirst() throws Exception {
    record(ADMIN, AuditLog.CANCEL_REQUESTED, Map.of("reason", "damaged", "amount_cents", 22_599L));
    record(Actor.SYSTEM, AuditLog.CANCELLED, Map.of("refund_id", "re_1"));

    mvc.perform(history().header("X-User-Roles", "admin"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.entries.length()").value(2))
        .andExpect(jsonPath("$.entries[0].action").value("order.cancelled"))
        .andExpect(jsonPath("$.entries[0].actor_id").value("system"))
        .andExpect(jsonPath("$.entries[0].actor_email").isEmpty())
        .andExpect(jsonPath("$.entries[0].details.refund_id").value("re_1"))
        .andExpect(jsonPath("$.entries[1].action").value("order.cancel_requested"))
        .andExpect(jsonPath("$.entries[1].actor_email").value("admin@example.com"))
        .andExpect(jsonPath("$.entries[1].entity_type").value("order"))
        .andExpect(jsonPath("$.entries[1].entity_id").value(order.getId()))
        .andExpect(jsonPath("$.entries[1].entity_label").value(order.getOrderNumber()))
        .andExpect(jsonPath("$.entries[1].details.amount_cents").value(22_599))
        .andExpect(jsonPath("$.entries[1].occurred_at").isNotEmpty())
        .andExpect(jsonPath("$.next_before").isEmpty());
  }

  @Test
  void pagesByCursor() throws Exception {
    record(ADMIN, "first", Map.of());
    record(ADMIN, "second", Map.of());

    String page =
        mvc.perform(history().param("limit", "1").header("X-User-Roles", "admin"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(1))
            .andExpect(jsonPath("$.entries[0].action").value("second"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String cursor = JsonPath.read(page, "$.next_before").toString();

    mvc.perform(
            get("/admin/audit")
                .param("before", cursor)
                .param("limit", "1")
                .header("X-User-Roles", "admin"))
        .andExpect(jsonPath("$.entries[0].action").value("first"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"before=x", "before=0", "limit=0", "entity_type=order", "entity_id=1"})
  void aBadFilterReturns400(String query) throws Exception {
    mvc.perform(get("/admin/audit?" + query).header("X-User-Roles", "admin"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void requiresTheAdminRole() throws Exception {
    mvc.perform(history()).andExpect(status().isForbidden());
    mvc.perform(history().header("X-User-Roles", "customer")).andExpect(status().isForbidden());
  }

  @Test
  void rollingBackTheChangeAlsoRemovesTheRecord() {
    tx.executeWithoutResult(
        status -> {
          audit.record(ADMIN, AuditLog.CANCEL_REQUESTED, order, Map.of());
          assertThat(storedEntries()).isEqualTo(1);
          status.setRollbackOnly();
        });

    assertThat(storedEntries()).isZero();
  }

  @Test
  void refusesToRecordOutsideATransaction() {
    assertThatThrownBy(() -> audit.record(ADMIN, AuditLog.CANCELLED, order, Map.of()))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(storedEntries()).isZero();
  }

  private MockHttpServletRequestBuilder history() {
    return get("/admin/audit")
        .param("entity_type", "order")
        .param("entity_id", order.getId().toString());
  }

  private void record(Actor actor, String action, Map<String, Object> details) {
    tx.executeWithoutResult(status -> audit.record(actor, action, order, details));
  }

  private int storedEntries() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_log WHERE entity_id = ?", Integer.class, order.getId());
  }
}
