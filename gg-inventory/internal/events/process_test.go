package events

import (
	"context"
	"errors"
	"log/slog"
	"testing"

	"github.com/stretchr/testify/require"
	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel"
)

type fakeHandler struct {
	committed, released, returned []int64
	err                           error
}

func (h *fakeHandler) CommitOrder(_ context.Context, id int64) error {
	h.committed = append(h.committed, id)
	return h.err
}

func (h *fakeHandler) ReleaseOrder(_ context.Context, id int64) error {
	h.released = append(h.released, id)
	return h.err
}

func (h *fakeHandler) ReturnOrder(_ context.Context, id int64) error {
	h.returned = append(h.returned, id)
	return h.err
}

type fakeDedup map[string]bool

func (d fakeDedup) IsConsumed(_ context.Context, id string) (bool, error) { return d[id], nil }

func (d fakeDedup) MarkConsumed(_ context.Context, id, _, _ string) error {
	d[id] = true
	return nil
}

// newTestConsumer builds a consumer without a Kafka client: enough to drive process.
func newTestConsumer(h Handler, d DedupStore) *Consumer {
	return &Consumer{
		handler: h, dedup: d, group: "test", topic: ordersTopic, logger: slog.Default(),
		propagator: otel.GetTextMapPropagator(), tracer: otel.Tracer("test"),
	}
}

func record(eventID, eventType string, orderID int64) *kgo.Record {
	return &kgo.Record{Topic: ordersTopic, Value: orderEvent(eventID, eventType, orderID)}
}

func TestProcessRoutesEachOrderEvent(t *testing.T) {
	ctx := context.Background()
	h := &fakeHandler{}
	c := newTestConsumer(h, fakeDedup{})

	require.NoError(t, c.process(ctx, record("e1", "OrderPlaced", 40))) // ignored
	require.NoError(t, c.process(ctx, record("e2", "OrderConfirmed", 41)))
	require.NoError(t, c.process(ctx, record("e3", "OrderFailed", 42)))
	require.NoError(t, c.process(ctx, record("e4", "OrderCancelled", 43)))

	require.Equal(t, []int64{41}, h.committed)
	require.Equal(t, []int64{42}, h.released)
	require.Equal(t, []int64{43}, h.returned)
}

func TestDuplicateOrderCancelledIsSkipped(t *testing.T) {
	ctx := context.Background()
	h := &fakeHandler{}
	c := newTestConsumer(h, fakeDedup{})

	require.NoError(t, c.process(ctx, record("e1", "OrderCancelled", 42)))
	require.NoError(t, c.process(ctx, record("e1", "OrderCancelled", 42)))

	require.Equal(t, []int64{42}, h.returned)
}

func TestFailedOrderCancelledIsNotMarkedConsumed(t *testing.T) {
	d := fakeDedup{}
	c := newTestConsumer(&fakeHandler{err: errors.New("db down")}, d)

	require.Error(t, c.process(context.Background(), record("e1", "OrderCancelled", 42)))
	require.False(t, d["e1"], "a failed return must stay retryable")
}
