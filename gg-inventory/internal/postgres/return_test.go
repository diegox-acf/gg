package postgres

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"github.com/diegox-acf/gg-inventory/internal/inventory"
)

func reserveOne(t *testing.T, repo *Repository, orderID, productID int64, qty int) *inventory.Reservation {
	t.Helper()
	res, err := repo.Reserve(context.Background(), inventory.ReserveRequest{
		OrderID:        orderID,
		IdempotencyKey: fmt.Sprintf("%s-%d", t.Name(), orderID),
		Items:          []inventory.ReservationItem{{ProductID: productID, Quantity: qty}},
	})
	require.NoError(t, err)
	require.Len(t, res, 1)
	return res[0]
}

func requireStock(t *testing.T, repo *Repository, productID int64, available, reserved int) {
	t.Helper()
	st, err := repo.GetStock(context.Background(), productID)
	require.NoError(t, err)
	require.Equal(t, available, st.Available, "available")
	require.Equal(t, reserved, st.Reserved, "reserved")
}

func countStockReturned(t *testing.T, pool *pgxpool.Pool, reservationID int64) int {
	t.Helper()
	var n int
	require.NoError(t, pool.QueryRow(context.Background(),
		"SELECT COUNT(*) FROM outbox WHERE event_type='StockReturned' "+
			"AND topic='inventory.stock-released' AND aggregate_id=$1", reservationID).Scan(&n))
	return n
}

// setupRepo seeds product 1 with 5 available.
func TestReturnCommittedReservation(t *testing.T) {
	ctx := context.Background()
	repo, pool := setupRepo(t)

	// A second order keeps 1 unit reserved throughout: a return must not touch it.
	other := reserveOne(t, repo, 41, 1, 1)
	res := reserveOne(t, repo, 40, 1, 2)

	// Still RESERVED: nothing to return, and returning it is rejected.
	ids, err := repo.CommittedReservationIDsByOrder(ctx, 40)
	require.NoError(t, err)
	require.Empty(t, ids)
	_, err = repo.Return(ctx, res.ReservationID)
	require.ErrorIs(t, err, inventory.ErrInvalidTransition)
	requireStock(t, repo, 1, 2, 3)

	_, err = repo.Commit(ctx, res.ReservationID)
	require.NoError(t, err)
	requireStock(t, repo, 1, 2, 1)
	ids, err = repo.CommittedReservationIDsByOrder(ctx, 40)
	require.NoError(t, err)
	require.Equal(t, []string{res.ReservationID}, ids)

	// Return: available += qty; reserved unchanged (Commit already took it out).
	returned, err := repo.Return(ctx, res.ReservationID)
	require.NoError(t, err)
	require.Equal(t, inventory.ReservationReturned, returned.Status)
	requireStock(t, repo, 1, 4, 1)
	require.Equal(t, 1, countStockReturned(t, pool, res.ID))

	// Idempotent: a second return succeeds without crediting stock or emitting again.
	_, err = repo.Return(ctx, res.ReservationID)
	require.NoError(t, err)
	requireStock(t, repo, 1, 4, 1)
	require.Equal(t, 1, countStockReturned(t, pool, res.ID))
	ids, err = repo.CommittedReservationIDsByOrder(ctx, 40)
	require.NoError(t, err)
	require.Empty(t, ids)

	_, err = repo.Release(ctx, other.ReservationID)
	require.NoError(t, err)
	requireStock(t, repo, 1, 5, 0)
}

// Overlapping deliveries of one OrderCancelled (e.g. during a consumer rebalance) must
// credit the stock once, not once per caller. Holding the stock row forces the overlap:
// both callers are inside their transaction before either can finish.
func TestOverlappingReturnsCreditStockOnce(t *testing.T) {
	ctx := context.Background()
	repo, pool := setupRepo(t)
	res := reserveOne(t, repo, 50, 1, 2)
	_, err := repo.Commit(ctx, res.ReservationID)
	require.NoError(t, err)

	hold, err := pool.Begin(ctx)
	require.NoError(t, err)
	defer hold.Rollback(ctx)
	_, err = hold.Exec(ctx, "SELECT 1 FROM stock WHERE product_id = 1 FOR UPDATE")
	require.NoError(t, err)

	errs := make(chan error, 2)
	for range 2 {
		go func() {
			_, err := repo.Return(ctx, res.ReservationID)
			errs <- err
		}()
	}
	require.Eventually(t, func() bool {
		var blocked int
		err := pool.QueryRow(ctx,
			"SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() "+
				"AND wait_event_type = 'Lock'").Scan(&blocked)
		return err == nil && blocked == 2
	}, 10*time.Second, 20*time.Millisecond, "both returns should be waiting on a lock")
	require.NoError(t, hold.Rollback(ctx))

	require.NoError(t, <-errs)
	require.NoError(t, <-errs)
	requireStock(t, repo, 1, 5, 0)
	require.Equal(t, 1, countStockReturned(t, pool, res.ID))
}
