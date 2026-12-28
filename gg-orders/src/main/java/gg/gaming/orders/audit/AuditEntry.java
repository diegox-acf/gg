package gg.gaming.orders.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One row of the append-only audit log (ADR-024). Never updated or deleted. */
@Entity
@Immutable
@Table(name = "audit_log")
public class AuditEntry {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @CreationTimestamp
  @Column(name = "occurred_at", nullable = false)
  private Instant occurredAt;

  @Column(name = "actor_id", nullable = false)
  private String actorId;

  @Column(name = "actor_email")
  private String actorEmail;

  @Column(nullable = false)
  private String action;

  @Column(name = "entity_type", nullable = false)
  private String entityType;

  @Column(name = "entity_id", nullable = false)
  private long entityId;

  @Column(name = "entity_label", nullable = false)
  private String entityLabel;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false)
  private Map<String, Object> details;

  /** W3C trace id (32 hex) of the request that made the change. */
  @Column(name = "trace_id")
  private String traceId;

  protected AuditEntry() {
    // JPA
  }

  AuditEntry(
      Actor actor,
      String action,
      String entityType,
      long entityId,
      String entityLabel,
      Map<String, Object> details,
      String traceId) {
    this.actorId = actor.id();
    this.actorEmail = actor.email();
    this.action = action;
    this.entityType = entityType;
    this.entityId = entityId;
    this.entityLabel = entityLabel;
    this.details = details;
    this.traceId = traceId;
  }

  public Long getId() {
    return id;
  }

  public Instant getOccurredAt() {
    return occurredAt;
  }

  public String getActorId() {
    return actorId;
  }

  public String getActorEmail() {
    return actorEmail;
  }

  public String getAction() {
    return action;
  }

  public String getEntityType() {
    return entityType;
  }

  public long getEntityId() {
    return entityId;
  }

  public String getEntityLabel() {
    return entityLabel;
  }

  public Map<String, Object> getDetails() {
    return details;
  }

  public String getTraceId() {
    return traceId;
  }
}
