package inventory

import (
	"encoding/json"
	"time"
)

const (
	// AuditStockRestocked is the only admin change Inventory makes (ADR-024).
	AuditStockRestocked = "stock.restocked"

	// AuditEntityStock entries are identified by product id, like stock itself.
	AuditEntityStock = "stock"
)

// Actor is the admin making a change, as forwarded by the BFF (ADR-022).
type Actor struct {
	ID    string
	Email string
}

// AuditEntry is one row of the append-only audit log.
type AuditEntry struct {
	ID          int64           `json:"id"`
	OccurredAt  time.Time       `json:"occurred_at"`
	ActorID     string          `json:"actor_id"`
	ActorEmail  *string         `json:"actor_email"`
	Action      string          `json:"action"`
	EntityType  string          `json:"entity_type"`
	EntityID    int64           `json:"entity_id"`
	EntityLabel string          `json:"entity_label"`
	Details     json.RawMessage `json:"details"`
	TraceID     *string         `json:"trace_id"`
}

// AuditFilter selects a page of audit entries, newest first. Before is the cursor (0 = from the
// newest). EntityType and EntityID go together; an empty EntityType means every entity.
type AuditFilter struct {
	Before     int64
	EntityType string
	EntityID   int64
	Limit      int
}

// AuditPage is one page of entries. NextBefore is the next page's cursor, nil on the last page.
type AuditPage struct {
	Entries    []*AuditEntry `json:"entries"`
	NextBefore *int64        `json:"next_before"`
}
