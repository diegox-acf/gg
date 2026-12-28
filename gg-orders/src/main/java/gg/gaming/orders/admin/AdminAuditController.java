package gg.gaming.orders.admin;

import gg.gaming.orders.audit.AuditEntry;
import gg.gaming.orders.audit.AuditLogRepository;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The order audit log (ADR-024), behind the same {@code /admin/**} role guard as the rest. */
@RestController
@RequestMapping("/admin/audit")
class AdminAuditController {

  private static final int MAX_LIMIT = 100;

  private final AuditLogRepository auditLog;

  AdminAuditController(AuditLogRepository auditLog) {
    this.auditLog = auditLog;
  }

  /** Newest first, paged by the {@code before=<id>} cursor; optionally one entity's history. */
  @GetMapping
  AuditPageResponse list(
      @RequestParam(value = "before", required = false) Long before,
      @RequestParam(value = "limit", defaultValue = "50") int limit,
      @RequestParam(value = "entity_type", required = false) String entityType,
      @RequestParam(value = "entity_id", required = false) Long entityId) {
    if (before != null && before < 1) {
      throw new InvalidAdminQueryException("invalid before");
    }
    if (limit < 1) {
      throw new InvalidAdminQueryException("invalid limit");
    }
    boolean hasType = entityType != null && !entityType.isBlank();
    if (hasType != (entityId != null)) {
      throw new InvalidAdminQueryException("entity_type and entity_id must be given together");
    }

    int size = Math.min(limit, MAX_LIMIT);
    long cursor = before == null ? Long.MAX_VALUE : before;
    Pageable onePastThePage = Pageable.ofSize(size + 1);
    List<AuditEntry> found =
        hasType
            ? auditLog.findByEntityTypeAndEntityIdAndIdLessThanOrderByIdDesc(
                entityType, entityId, cursor, onePastThePage)
            : auditLog.findByIdLessThanOrderByIdDesc(cursor, onePastThePage);
    return AuditPageResponse.of(found, size);
  }
}
