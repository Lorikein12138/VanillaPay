package db

import (
	"context"
	"time"

	"github.com/jackc/pgx/v5"
)

// FinalizeOverdueAmountReservations transitions overdue pending orders that
// hold an amount and snapshots the current protection period. Allocation
// calls this with the merchant lock; a protection-setting update calls it for
// all merchants (merchantID == 0) under the exclusive settings lock.
func FinalizeOverdueAmountReservations(ctx context.Context, tx pgx.Tx, now time.Time, merchantID int64) error {
	query := `WITH expired AS (
		UPDATE orders o SET status='expired',expire_reason='timeout',updated_at=$1
		FROM amount_reservations r WHERE r.order_id=o.id AND o.status='pending' AND o.expires_at<=$1`
	args := []any{now}
	if merchantID != 0 {
		query += ` AND r.merchant_id=$2 AND o.merchant_id=$2`
		args = append(args, merchantID)
	}
	query += ` RETURNING o.id,o.expires_at
	) UPDATE amount_reservations r
		SET release_after=e.expires_at+make_interval(mins=>COALESCE((s.payment->>'amount_protection_minutes')::integer,5))
		FROM expired e CROSS JOIN site_settings s WHERE r.order_id=e.id AND r.release_after IS NULL AND s.singleton`
	_, err := tx.Exec(ctx, query, args...)
	return err
}
