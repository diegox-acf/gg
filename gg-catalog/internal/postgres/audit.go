package postgres

import (
	"context"
	"encoding/json"
	"fmt"

	"github.com/jackc/pgx/v5"
	"go.opentelemetry.io/otel/trace"

	"github.com/diegox-acf/gg-catalog/internal/catalog"
)

// recordAudit writes one audit entry about a product. It takes the change's own transaction, so
// neither can be committed without the other (ADR-024).
func recordAudit(
	ctx context.Context, tx pgx.Tx, actor catalog.Actor, action string, productID int64, productName string, details map[string]any,
) error {
	payload, err := json.Marshal(details)
	if err != nil {
		return fmt.Errorf("marshal audit details: %w", err)
	}
	var traceID string
	if sc := trace.SpanContextFromContext(ctx); sc.HasTraceID() {
		traceID = sc.TraceID().String()
	}
	if _, err := tx.Exec(ctx, queryInsertAudit,
		actor.ID, nullable(actor.Email), action,
		catalog.AuditEntityProduct, productID, productName, string(payload), nullable(traceID),
	); err != nil {
		return fmt.Errorf("write audit %s: %w", action, err)
	}
	return nil
}

// ListAudit returns a page of the audit log, newest first.
func (r *Repository) ListAudit(ctx context.Context, f catalog.AuditFilter) (*catalog.AuditPage, error) {
	// One extra row tells us whether there is another page.
	rows, err := r.pool.Query(ctx, queryListAudit, f.Before, f.EntityType, f.EntityID, f.Limit+1)
	if err != nil {
		return nil, fmt.Errorf("list audit: %w", err)
	}
	defer rows.Close()

	page := &catalog.AuditPage{Entries: []*catalog.AuditEntry{}}
	for rows.Next() {
		e := &catalog.AuditEntry{}
		if err := rows.Scan(
			&e.ID, &e.OccurredAt, &e.ActorID, &e.ActorEmail, &e.Action,
			&e.EntityType, &e.EntityID, &e.EntityLabel, &e.Details, &e.TraceID,
		); err != nil {
			return nil, fmt.Errorf("list audit scan: %w", err)
		}
		page.Entries = append(page.Entries, e)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("list audit rows: %w", err)
	}
	if len(page.Entries) > f.Limit {
		page.Entries = page.Entries[:f.Limit]
		page.NextBefore = &page.Entries[f.Limit-1].ID
	}
	return page, nil
}

// nullable maps "" to a SQL NULL so a missing value isn't stored as an empty string.
func nullable(s string) any {
	if s == "" {
		return nil
	}
	return s
}
