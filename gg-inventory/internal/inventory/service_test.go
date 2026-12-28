package inventory

import (
	"context"
	"errors"
	"testing"

	"github.com/stretchr/testify/require"
)

// stubRepo records whether it was invoked and returns canned values. Validation
// failures must never reach the repository.
type stubRepo struct {
	called      bool
	reservation *Reservation
}

func (s *stubRepo) GetStock(context.Context, int64) (*Stock, error) {
	s.called = true
	return &Stock{}, nil
}

func (s *stubRepo) ListStock(context.Context, StockListFilter) (*StockPage, error) {
	s.called = true
	return &StockPage{}, nil
}

func (s *stubRepo) Restock(context.Context, Actor, int64, int) (*Stock, error) {
	s.called = true
	return &Stock{}, nil
}

func (s *stubRepo) ListAudit(context.Context, AuditFilter) (*AuditPage, error) {
	s.called = true
	return &AuditPage{}, nil
}

func (s *stubRepo) Reserve(context.Context, ReserveRequest) ([]*Reservation, error) {
	s.called = true
	return []*Reservation{s.reservation}, nil
}

func (s *stubRepo) Commit(context.Context, string) (*Reservation, error) {
	s.called = true
	return s.reservation, nil
}

func (s *stubRepo) Release(context.Context, string) (*Reservation, error) {
	s.called = true
	return s.reservation, nil
}

func (s *stubRepo) ReservationIDsByOrder(context.Context, int64) ([]string, error) {
	s.called = true
	if s.reservation == nil {
		return nil, nil
	}
	return []string{s.reservation.ReservationID}, nil
}

func (s *stubRepo) Return(context.Context, string) (*Reservation, error) {
	s.called = true
	return s.reservation, nil
}

func (s *stubRepo) CommittedReservationIDsByOrder(context.Context, int64) ([]string, error) {
	s.called = true
	if s.reservation == nil {
		return nil, nil
	}
	return []string{s.reservation.ReservationID}, nil
}

func (s *stubRepo) Expire(context.Context, string) (*Reservation, error) {
	s.called = true
	return s.reservation, nil
}

func (s *stubRepo) ExpiredReservationIDs(context.Context, int) ([]string, error) {
	s.called = true
	if s.reservation == nil {
		return nil, nil
	}
	return []string{s.reservation.ReservationID}, nil
}

func TestRestockValidation(t *testing.T) {
	cases := []struct {
		name       string
		productID  int64
		quantity   int
		wantErr    bool
		wantCalled bool
	}{
		{"valid", 1, 5, false, true},
		{"zero quantity", 1, 0, true, false},
		{"negative quantity", 1, -3, true, false},
		{"zero product id", 0, 5, true, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			repo := &stubRepo{}
			_, err := NewService(repo).Restock(context.Background(), Actor{ID: "admin-1"}, tc.productID, tc.quantity)
			if tc.wantErr {
				require.Error(t, err)
			} else {
				require.NoError(t, err)
			}
			require.Equal(t, tc.wantCalled, repo.called)
		})
	}
}

func TestReserveValidation(t *testing.T) {
	valid := ReserveRequest{
		OrderID:        1,
		IdempotencyKey: "k",
		Items:          []ReservationItem{{ProductID: 1, Quantity: 2}},
	}

	cases := []struct {
		name       string
		req        ReserveRequest
		wantErr    bool
		wantCalled bool
	}{
		{"valid", valid, false, true},
		{"zero order id", ReserveRequest{OrderID: 0, IdempotencyKey: "k", Items: valid.Items}, true, false},
		{"missing key", ReserveRequest{OrderID: 1, Items: valid.Items}, true, false},
		{"no items", ReserveRequest{OrderID: 1, IdempotencyKey: "k"}, true, false},
		{"zero quantity", ReserveRequest{OrderID: 1, IdempotencyKey: "k", Items: []ReservationItem{{ProductID: 1, Quantity: 0}}}, true, false},
		{"negative quantity", ReserveRequest{OrderID: 1, IdempotencyKey: "k", Items: []ReservationItem{{ProductID: 1, Quantity: -1}}}, true, false},
		{"zero product id", ReserveRequest{OrderID: 1, IdempotencyKey: "k", Items: []ReservationItem{{ProductID: 0, Quantity: 1}}}, true, false},
		{"duplicate product", ReserveRequest{OrderID: 1, IdempotencyKey: "k", Items: []ReservationItem{{ProductID: 1, Quantity: 1}, {ProductID: 1, Quantity: 1}}}, true, false},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			repo := &stubRepo{reservation: &Reservation{}}
			svc := NewService(repo)

			_, err := svc.Reserve(context.Background(), tc.req)

			gotErr := err != nil
			if gotErr != tc.wantErr {
				t.Fatalf("error = %v, wantErr = %v", err, tc.wantErr)
			}
			if tc.wantErr && !errors.Is(err, ErrInvalidRequest) {
				t.Fatalf("error = %v, want ErrInvalidRequest", err)
			}
			if repo.called != tc.wantCalled {
				t.Fatalf("repo called = %v, want %v", repo.called, tc.wantCalled)
			}
		})
	}
}

func TestGetStockValidation(t *testing.T) {
	repo := &stubRepo{}
	svc := NewService(repo)
	if _, err := svc.GetStock(context.Background(), 0); !errors.Is(err, ErrInvalidRequest) {
		t.Fatalf("GetStock(0) error = %v, want ErrInvalidRequest", err)
	}
	if repo.called {
		t.Fatal("repo should not be called on invalid input")
	}
}

func TestCommitReleaseValidation(t *testing.T) {
	repo := &stubRepo{}
	svc := NewService(repo)
	if _, err := svc.Commit(context.Background(), ""); !errors.Is(err, ErrInvalidRequest) {
		t.Fatalf("Commit(\"\") error = %v, want ErrInvalidRequest", err)
	}
	if _, err := svc.Release(context.Background(), ""); !errors.Is(err, ErrInvalidRequest) {
		t.Fatalf("Release(\"\") error = %v, want ErrInvalidRequest", err)
	}
	if repo.called {
		t.Fatal("repo should not be called on invalid input")
	}
}

// returnRepo serves an order's COMMITTED ids and records what gets returned.
type returnRepo struct {
	stubRepo
	committed map[int64][]string
	returned  []string
	failOn    string
}

func (r *returnRepo) CommittedReservationIDsByOrder(_ context.Context, orderID int64) ([]string, error) {
	return r.committed[orderID], nil
}

func (r *returnRepo) Return(_ context.Context, id string) (*Reservation, error) {
	if id == r.failOn {
		return nil, ErrStockConflict
	}
	r.returned = append(r.returned, id)
	return &Reservation{ReservationID: id, Status: ReservationReturned}, nil
}

func TestReturnOrder(t *testing.T) {
	ctx := context.Background()

	t.Run("returns every committed reservation of that order", func(t *testing.T) {
		repo := &returnRepo{committed: map[int64][]string{42: {"r1", "r2"}, 43: {"other"}}}
		require.NoError(t, NewService(repo).ReturnOrder(ctx, 42))
		require.Equal(t, []string{"r1", "r2"}, repo.returned)
	})

	t.Run("no-op when nothing is committed", func(t *testing.T) {
		repo := &returnRepo{}
		require.NoError(t, NewService(repo).ReturnOrder(ctx, 42))
		require.Empty(t, repo.returned)
	})

	t.Run("surfaces a failure so the event is retried", func(t *testing.T) {
		repo := &returnRepo{committed: map[int64][]string{42: {"r1", "r2"}}, failOn: "r2"}
		require.ErrorIs(t, NewService(repo).ReturnOrder(ctx, 42), ErrStockConflict)
	})

	t.Run("rejects a non-positive order id", func(t *testing.T) {
		require.ErrorIs(t, NewService(&returnRepo{}).ReturnOrder(ctx, 0), ErrInvalidRequest)
	})
}
