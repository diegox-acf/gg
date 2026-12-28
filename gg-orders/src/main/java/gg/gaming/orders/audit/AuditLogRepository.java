package gg.gaming.orders.audit;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.Repository;

/** Deliberately not a {@code JpaRepository}: the log can be appended to and read, nothing else. */
public interface AuditLogRepository extends Repository<AuditEntry, Long> {

  AuditEntry save(AuditEntry entry);

  List<AuditEntry> findByIdLessThanOrderByIdDesc(long before, Pageable limit);

  List<AuditEntry> findByEntityTypeAndEntityIdAndIdLessThanOrderByIdDesc(
      String entityType, long entityId, long before, Pageable limit);
}
