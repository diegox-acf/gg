package catalog

import (
	"encoding/json"
	"reflect"
	"time"
)

// Audit actions recorded by Catalog (ADR-024).
const (
	AuditProductCreated = "product.created"
	AuditProductUpdated = "product.updated"
	AuditProductDeleted = "product.deleted"
	AuditImageUploaded  = "image.uploaded"
	AuditImageDeleted   = "image.deleted"

	// AuditEntityProduct is the only entity Catalog audits; image changes belong to their product.
	AuditEntityProduct = "product"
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

// FieldChange is one edited field in a product.updated entry.
type FieldChange struct {
	Old any `json:"old"`
	New any `json:"new"`
}

// ProductFields returns a product's editable fields, keyed by their API names.
func ProductFields(p *Product) map[string]any {
	return map[string]any{
		"sku":          p.SKU,
		"slug":         p.Slug,
		"name":         p.Name,
		"brand":        p.Brand,
		"description":  p.Description,
		"category_id":  p.CategoryID,
		"price_cents":  p.PriceCents,
		"currency":     p.Currency,
		"specs":        p.Specs,
		"stock_status": p.StockStatus,
	}
}

// ProductChanges returns the fields that differ between two stored versions of a product. Both
// must come from the database: Postgres normalizes jsonb, so equal specs compare equal.
func ProductChanges(before, after *Product) map[string]FieldChange {
	old, changes := ProductFields(before), map[string]FieldChange{}
	for field, value := range ProductFields(after) {
		if !reflect.DeepEqual(old[field], value) {
			changes[field] = FieldChange{Old: old[field], New: value}
		}
	}
	return changes
}
