package postgres

// Raw SQL lives here as package-level constants (no ORM). Scan order in
// rows.Scan(...) must exactly match the SELECT column order.

// reservation_id::text so pgx scans the UUID straight into a Go string.
const reservationCols = `
	id, reservation_id::text, order_id, product_id, quantity, status,
	idempotency_key, expires_at, created_at, updated_at`

const (
	queryGetStock = `
		SELECT product_id, available, reserved, version, updated_at
		FROM stock
		WHERE product_id = $1`

	// Admin stock listing. $1 = low-stock flag, $2 = threshold (applied only when $1):
	// "$1 = false OR available <= $2" passes all rows unless the low-stock filter is on.
	queryListStock = `
		SELECT product_id, available, reserved, version, updated_at
		FROM stock
		WHERE ($1 = false OR available <= $2)
		ORDER BY product_id
		LIMIT $3 OFFSET $4`

	queryCountStock = `
		SELECT COUNT(*) FROM stock
		WHERE ($1 = false OR available <= $2)`

	// Optimistic read: no row lock. The CAS UPDATE below guards on the version
	// we read here; a concurrent writer bumps version and our UPDATE matches 0 rows.
	querySelectStock = `
		SELECT available, reserved, version
		FROM stock
		WHERE product_id = $1`

	// Compare-and-swap stock mutation. dAvailable/dReserved are signed deltas.
	// Guards: version must match (optimistic lock) and neither column may go
	// negative (defence in depth alongside the CHECK constraints).
	queryUpdateStockCAS = `
		UPDATE stock
		SET available  = available + $2,
		    reserved   = reserved  + $3,
		    version    = version + 1,
		    updated_at = NOW()
		WHERE product_id = $1
		  AND version    = $4
		  AND available + $2 >= 0
		  AND reserved  + $3 >= 0`

	querySelectReservationByKey = `
		SELECT ` + reservationCols + `
		FROM reservations
		WHERE idempotency_key = $1`

	// Locks the row so overlapping transitions of one reservation serialize: the second
	// caller waits, then sees the new status instead of moving the stock again.
	querySelectReservationForUpdate = `
		SELECT ` + reservationCols + `
		FROM reservations
		WHERE reservation_id = $1
		FOR UPDATE`

	queryInsertReservation = `
		INSERT INTO reservations
			(order_id, product_id, quantity, status, idempotency_key, expires_at)
		VALUES ($1, $2, $3, 'RESERVED', $4, $5)
		RETURNING ` + reservationCols

	queryUpdateReservationStatus = `
		UPDATE reservations
		SET status = $2, updated_at = NOW()
		WHERE id = $1`

	queryInsertOutbox = `
		INSERT INTO outbox
			(aggregate_type, aggregate_id, event_type, topic, payload, trace_id, traceparent)
		VALUES ('Reservation', $1, $2, $3, $4::jsonb, $5, $6)`

	// Stock-level outbox event (e.g. manual restock). aggregate is the Stock row
	// (aggregate_id = product_id), distinct from the reservation events above.
	queryInsertStockOutbox = `
		INSERT INTO outbox
			(aggregate_type, aggregate_id, event_type, topic, payload, trace_id, traceparent)
		VALUES ('Stock', $1, $2, $3, $4::jsonb, $5, $6)`

	// Existence probe so a restock against an unknown product returns a clean 404
	// rather than the optimistic-lock "insufficient stock" path.
	queryStockExists = `SELECT 1 FROM stock WHERE product_id = $1`

	// Outbox relay (Milestone C). Oldest-first batch of unpublished rows, claimed with
	// FOR UPDATE SKIP LOCKED so concurrent pollers take disjoint rows without blocking;
	// the lock is held until the surrounding tx commits (by which point the rows are
	// stamped published). payload::text so pgx scans JSONB straight into a Go string.
	querySelectUnpublishedOutbox = `
		SELECT id, event_id::text, aggregate_type, aggregate_id, event_type, topic,
		       payload::text, COALESCE(trace_id, ''), COALESCE(traceparent, ''), created_at
		FROM outbox
		WHERE published_at IS NULL
		ORDER BY created_at
		LIMIT $1
		FOR UPDATE SKIP LOCKED`

	queryMarkOutboxPublished = `
		UPDATE outbox SET published_at = NOW() WHERE id = $1`

	// RESERVED reservations of an order — the set to commit/release when its terminal
	// OrderConfirmed/OrderFailed event arrives. Already-committed/released rows are excluded,
	// so re-applying the same terminal event is a no-op (idempotent).
	queryReservationIDsByOrder = `
		SELECT reservation_id::text
		FROM reservations
		WHERE order_id = $1 AND status = 'RESERVED'`

	// COMMITTED reservations of an order — the set to return when its OrderCancelled
	// event arrives. Already-returned rows are excluded, so a redelivery is a no-op.
	queryCommittedReservationIDsByOrder = `
		SELECT reservation_id::text
		FROM reservations
		WHERE order_id = $1 AND status = 'COMMITTED'`

	// Sweeper work set (D3): RESERVED reservations past their TTL. Backed by the partial
	// index idx_reservations_expiry; ordered oldest-first so the longest-abandoned go first.
	queryExpiredReservationIDs = `
		SELECT reservation_id::text
		FROM reservations
		WHERE status = 'RESERVED' AND expires_at < NOW()
		ORDER BY expires_at
		LIMIT $1`

	// Consumer-side dedup (ADR-019).
	queryIsEventConsumed = `SELECT EXISTS(SELECT 1 FROM consumed_events WHERE event_id = $1)`

	queryMarkEventConsumed = `
		INSERT INTO consumed_events (event_id, consumer_group, topic)
		VALUES ($1, $2, $3)
		ON CONFLICT (event_id) DO NOTHING`
)

const queryInsertAudit = `
INSERT INTO audit_log (actor_id, actor_email, action, entity_type, entity_id, entity_label, details, trace_id)
VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8)`

const queryListAudit = `
SELECT id, occurred_at, actor_id, actor_email, action, entity_type, entity_id, entity_label, details, trace_id
FROM audit_log
WHERE ($1::bigint = 0 OR id < $1)
  AND ($2::text = '' OR (entity_type = $2 AND entity_id = $3))
ORDER BY id DESC
LIMIT $4`
