package postgres

import (
	"context"
	"encoding/json"
	"fmt"

	"github.com/jackc/pgx/v5"

	"github.com/diegox-acf/gg-inventory/internal/inventory"
)

// recordAudit writes one audit entry about a product's stock. It takes the change's own transaction, so
// neither can be committed without the other (ADR-024).
func recordAudit(
	ctx context.Context, tx pgx.Tx, actor inventory.Actor, action string, productID int64, details map[string]any,
) error {
	payload, err := json.Marshal(details)
	if err != nil {
		return fmt.Errorf("marshal audit details: %w", err)
	}
	if _, err := tx.Exec(ctx, queryInsertAudit,
		actor.ID, nullable(actor.Email), action,
		inventory.AuditEntityStock, productID, fmt.Sprintf("Product %d", productID), string(payload), nullable(traceIDFromContext(ctx)),
	); err != nil {
		return fmt.Errorf("write audit %s: %w", action, err)
	}
	return nil
}

// ListAudit returns a page of the audit log, newest first.
func (r *Repository) ListAudit(ctx context.Context, f inventory.AuditFilter) (*inventory.AuditPage, error) {
	// One extra row tells us whether there is another page.
	rows, err := r.pool.Query(ctx, queryListAudit, f.Before, f.EntityType, f.EntityID, f.Limit+1)
	if err != nil {
		return nil, fmt.Errorf("list audit: %w", err)
	}
	defer rows.Close()

	page := &inventory.AuditPage{Entries: []*inventory.AuditEntry{}}
	for rows.Next() {
		e := &inventory.AuditEntry{}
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
