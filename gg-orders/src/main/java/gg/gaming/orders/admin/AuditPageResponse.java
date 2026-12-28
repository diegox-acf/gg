package gg.gaming.orders.admin;

import gg.gaming.orders.audit.AuditEntry;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One page of the audit log, newest first. Serialized snake_case, the same shape Catalog and
 * Inventory return. {@code nextBefore} is the next page's cursor, null on the last page.
 */
record AuditPageResponse(List<Entry> entries, Long nextBefore) {

  record Entry(
      long id,
      Instant occurredAt,
      String actorId,
      String actorEmail,
      String action,
      String entityType,
      long entityId,
      String entityLabel,
      Map<String, Object> details,
      String traceId) {

    private static Entry from(AuditEntry e) {
      return new Entry(
          e.getId(),
          e.getOccurredAt(),
          e.getActorId(),
          e.getActorEmail(),
          e.getAction(),
          e.getEntityType(),
          e.getEntityId(),
          e.getEntityLabel(),
          e.getDetails(),
          e.getTraceId());
    }
  }

  /** {@code found} holds up to one entry more than {@code limit}, which means there is more. */
  static AuditPageResponse of(List<AuditEntry> found, int limit) {
    List<Entry> page = found.stream().limit(limit).map(Entry::from).toList();
    return new AuditPageResponse(page, found.size() > limit ? page.getLast().id() : null);
  }
}
