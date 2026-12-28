package postgres

import (
	"context"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/stretchr/testify/require"

	"github.com/diegox-acf/gg-inventory/internal/inventory"
)

// setupRepo seeds product 1 (available 5) and product 2 (available 1).
func TestRestock(t *testing.T) {
	repo, pool := setupRepo(t)
	ctx := context.Background()

	actor := inventory.Actor{ID: "admin-1", Email: "admin@example.com"}
	s, err := repo.Restock(ctx, actor, 1, 10)
	require.NoError(t, err)
	require.Equal(t, 15, s.Available) // 5 + 10
	require.Equal(t, int64(1), s.Version)

	// A StockRestocked outbox event was written in the same transaction.
	var count int
	err = pool.QueryRow(ctx,
		"SELECT COUNT(*) FROM outbox WHERE event_type='StockRestocked' "+
			"AND topic='inventory.stock-released' AND aggregate_id=1",
	).Scan(&count)
	require.NoError(t, err)
	require.Equal(t, 1, count)

	// So was the audit entry.
	page, err := repo.ListAudit(ctx, inventory.AuditFilter{EntityType: inventory.AuditEntityStock, EntityID: 1, Limit: 50})
	require.NoError(t, err)
	require.Nil(t, page.NextBefore)
	require.Len(t, page.Entries, 1)
	e := page.Entries[0]
	require.Equal(t, inventory.AuditStockRestocked, e.Action)
	require.Equal(t, "admin-1", e.ActorID)
	require.Equal(t, "admin@example.com", *e.ActorEmail)
	require.Equal(t, "Product 1", e.EntityLabel)
	require.JSONEq(t, `{"quantity": 10, "available": 15}`, string(e.Details))

	// Unknown product → clean not-found, and nothing recorded.
	_, err = repo.Restock(ctx, actor, 999999, 5)
	require.ErrorIs(t, err, pgx.ErrNoRows)

	// A second restock pages behind the cursor.
	_, err = repo.Restock(ctx, actor, 2, 3)
	require.NoError(t, err)
	page, err = repo.ListAudit(ctx, inventory.AuditFilter{Limit: 1})
	require.NoError(t, err)
	require.Equal(t, int64(2), page.Entries[0].EntityID)
	require.NotNil(t, page.NextBefore)
	page, err = repo.ListAudit(ctx, inventory.AuditFilter{Before: *page.NextBefore, Limit: 1})
	require.NoError(t, err)
	require.Equal(t, int64(1), page.Entries[0].EntityID)
	require.Nil(t, page.NextBefore)

	// Without a record there is no restock.
	_, err = pool.Exec(ctx, "DROP TABLE audit_log")
	require.NoError(t, err)
	_, err = repo.Restock(ctx, actor, 1, 10)
	require.Error(t, err)
	s, err = repo.GetStock(ctx, 1)
	require.NoError(t, err)
	require.Equal(t, 15, s.Available)
}
