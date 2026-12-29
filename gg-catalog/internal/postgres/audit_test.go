package postgres

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"
	"go.opentelemetry.io/otel/trace"

	"github.com/diegox-acf/gg-catalog/internal/catalog"
)

var admin = catalog.Actor{ID: "admin-1", Email: "admin@example.com"}

// setupRepo spins a real Postgres in Docker and applies every migration, seed data included.
func setupRepo(t *testing.T) (*Repository, *pgxpool.Pool) {
	t.Helper()
	if testing.Short() {
		t.Skip("integration test requires Docker; skipped in -short mode")
	}
	ctx := context.Background()

	container, err := tcpostgres.Run(ctx, "postgres:17-alpine",
		tcpostgres.WithDatabase("gg_catalog"),
		tcpostgres.WithUsername("postgres"),
		tcpostgres.WithPassword("postgres"),
		tcpostgres.BasicWaitStrategies(), // Postgres restarts once while initializing, so an open port isn't enough
	)
	require.NoError(t, err)
	t.Cleanup(func() { _ = container.Terminate(ctx) })

	connStr, err := container.ConnectionString(ctx, "sslmode=disable")
	require.NoError(t, err)
	pool, err := pgxpool.New(ctx, connStr)
	require.NoError(t, err)
	t.Cleanup(pool.Close)

	files, err := filepath.Glob(filepath.Join("..", "..", "migrations", "*.up.sql"))
	require.NoError(t, err)
	require.NotEmpty(t, files)
	sort.Strings(files)
	for _, f := range files {
		sql, err := os.ReadFile(f)
		require.NoError(t, err)
		_, err = pool.Exec(ctx, string(sql))
		require.NoError(t, err, f)
	}
	return NewRepository(pool), pool
}

func newProduct(sku string) catalog.ProductWrite {
	return catalog.ProductWrite{
		SKU: sku, Slug: "slug-" + sku, Name: "Product " + sku, Brand: "GG", CategoryID: "gpu",
		PriceCents: 14900, Currency: "USD", StockStatus: catalog.StockStatusInStock,
		Specs: json.RawMessage(`{"vram": "16 GB", "tdp": "320W"}`),
	}
}

// One container serves every case; each works on its own product and reads only its history.
func TestAuditLog(t *testing.T) {
	repo, pool := setupRepo(t)
	ctx := context.Background()

	create := func(t *testing.T, sku string) *catalog.Product {
		t.Helper()
		p, err := repo.CreateProduct(ctx, admin, newProduct(sku))
		require.NoError(t, err)
		return p
	}
	history := func(t *testing.T, productID int64) []*catalog.AuditEntry {
		t.Helper()
		page, err := repo.ListAudit(ctx, catalog.AuditFilter{EntityType: catalog.AuditEntityProduct, EntityID: productID, Limit: 50})
		require.NoError(t, err)
		return page.Entries
	}

	t.Run("create records the actor, the new values and the trace", func(t *testing.T) {
		traceID, err := trace.TraceIDFromHex("4bf92f3577b34da6a3ce929d0e0e4736")
		require.NoError(t, err)
		traced := trace.ContextWithSpanContext(ctx, trace.NewSpanContext(trace.SpanContextConfig{
			TraceID: traceID, SpanID: trace.SpanID{1},
		}))
		p, err := repo.CreateProduct(traced, admin, newProduct("create"))
		require.NoError(t, err)

		entries := history(t, p.ID)
		require.Len(t, entries, 1)
		e := entries[0]
		require.Equal(t, catalog.AuditProductCreated, e.Action)
		require.Equal(t, "admin-1", e.ActorID)
		require.Equal(t, "admin@example.com", *e.ActorEmail)
		require.Equal(t, "Product create", e.EntityLabel)
		require.Equal(t, traceID.String(), *e.TraceID)
		require.False(t, e.OccurredAt.IsZero())
		require.JSONEq(t, `{"product": {"sku": "create", "slug": "slug-create", "name": "Product create",
			"brand": "GG", "description": "", "category_id": "gpu", "price_cents": 14900, "currency": "USD",
			"specs": {"vram": "16 GB", "tdp": "320W"}, "stock_status": "in-stock"}}`, string(e.Details))
	})

	t.Run("update records only the changed fields", func(t *testing.T) {
		p := create(t, "update")
		in := newProduct("update")
		in.PriceCents = 12900
		in.Specs = json.RawMessage(`{"tdp":"320W","vram":"16 GB"}`) // same specs, written differently
		_, err := repo.UpdateProduct(ctx, catalog.Actor{ID: "admin-2"}, p.ID, in)
		require.NoError(t, err)

		entries := history(t, p.ID)
		require.Len(t, entries, 2)
		require.Equal(t, catalog.AuditProductUpdated, entries[0].Action) // newest first
		require.Equal(t, "admin-2", entries[0].ActorID)
		require.Nil(t, entries[0].ActorEmail)
		require.JSONEq(t, `{"changes": {"price_cents": {"old": 14900, "new": 12900}}}`, string(entries[0].Details))
	})

	t.Run("an update that changes nothing records nothing", func(t *testing.T) {
		p := create(t, "same")
		_, err := repo.UpdateProduct(ctx, admin, p.ID, newProduct("same"))
		require.NoError(t, err)
		require.Len(t, history(t, p.ID), 1)
	})

	t.Run("image changes and the delete outlive the product", func(t *testing.T) {
		p := create(t, "images")
		img, err := repo.SaveImage(ctx, admin, &catalog.ProductImage{ProductID: p.ID, Key: "images/a.webp"})
		require.NoError(t, err)
		key, _, err := repo.DeleteImage(ctx, admin, img.ID)
		require.NoError(t, err)
		require.Equal(t, "images/a.webp", key)
		require.NoError(t, repo.DeleteProduct(ctx, admin, p.ID))

		entries := history(t, p.ID)
		require.Len(t, entries, 4)
		require.Equal(t, catalog.AuditProductDeleted, entries[0].Action)
		require.Contains(t, string(entries[0].Details), `"price_cents": 14900`)
		require.Equal(t, catalog.AuditImageDeleted, entries[1].Action)
		require.Equal(t, catalog.AuditImageUploaded, entries[2].Action)
		for _, e := range entries {
			require.Equal(t, "Product images", e.EntityLabel)
		}
		for _, e := range entries[1:3] {
			var details map[string]any
			require.NoError(t, json.Unmarshal(e.Details, &details))
			require.Equal(t, map[string]any{"image_id": float64(img.ID), "image_key": "images/a.webp"}, details)
		}
	})

	t.Run("a failed change records nothing", func(t *testing.T) {
		create(t, "taken")
		p := create(t, "other")
		in := newProduct("other")
		in.SKU = "taken"
		_, err := repo.UpdateProduct(ctx, admin, p.ID, in)
		require.Error(t, err)
		require.Len(t, history(t, p.ID), 1)

		_, err = repo.UpdateProduct(ctx, admin, 999999, in)
		require.ErrorIs(t, err, pgx.ErrNoRows)
		require.ErrorIs(t, repo.DeleteProduct(ctx, admin, 999999), pgx.ErrNoRows)
		_, _, err = repo.DeleteImage(ctx, admin, 999999)
		require.ErrorIs(t, err, pgx.ErrNoRows)
		require.Empty(t, history(t, 999999))
	})

	t.Run("a change that can't be recorded doesn't happen", func(t *testing.T) {
		p := create(t, "atomic")
		_, err := pool.Exec(ctx, "ALTER TABLE audit_log RENAME TO audit_log_off")
		require.NoError(t, err)
		defer func() {
			_, err := pool.Exec(ctx, "ALTER TABLE audit_log_off RENAME TO audit_log")
			require.NoError(t, err)
		}()
		in := newProduct("atomic")
		in.PriceCents = 1
		_, err = repo.UpdateProduct(ctx, admin, p.ID, in)
		require.Error(t, err)
		require.Error(t, repo.DeleteProduct(ctx, admin, p.ID))

		stored, err := repo.GetProduct(ctx, p.ID)
		require.NoError(t, err)
		require.Equal(t, int64(14900), stored.PriceCents)
	})

	t.Run("pages by cursor without gaps or repeats", func(t *testing.T) {
		var total int
		require.NoError(t, pool.QueryRow(ctx, "SELECT COUNT(*) FROM audit_log").Scan(&total))
		var ids []int64
		filter := catalog.AuditFilter{Limit: 4}
		for {
			page, err := repo.ListAudit(ctx, filter)
			require.NoError(t, err)
			for _, e := range page.Entries {
				ids = append(ids, e.ID)
			}
			if page.NextBefore == nil {
				break
			}
			filter.Before = *page.NextBefore
		}
		require.Len(t, ids, total)
		require.True(t, sort.SliceIsSorted(ids, func(i, j int) bool { return ids[i] > ids[j] }))
	})
}
