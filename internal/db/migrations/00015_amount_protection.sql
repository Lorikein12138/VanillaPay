-- +goose Up
ALTER TABLE site_settings ALTER COLUMN payment SET DEFAULT '{"min_amount_cents":1,"max_amount_cents":10000000,"default_ttl_seconds":300,"max_ttl_seconds":1800,"float_min_cents":0,"float_max_cents":99,"float_default_cents":10,"float_direction":"down","amount_protection_minutes":5}'::jsonb;
UPDATE site_settings SET payment=payment || '{"amount_protection_minutes":5}'::jsonb;

UPDATE amount_reservations r SET release_after=(CASE WHEN o.expire_reason IN ('cancelled','banned') THEN o.updated_at ELSE o.expires_at END)+interval '5 minutes'
FROM orders o WHERE r.order_id=o.id AND o.status='expired';
DELETE FROM amount_reservations r USING orders o WHERE r.order_id=o.id AND (o.status IN ('paid','refunded') OR (o.status='expired' AND r.release_after<=now()));

-- +goose Down
ALTER TABLE site_settings ALTER COLUMN payment SET DEFAULT '{"min_amount_cents":1,"max_amount_cents":10000000,"default_ttl_seconds":300,"max_ttl_seconds":1800,"float_min_cents":0,"float_max_cents":99,"float_default_cents":10,"float_direction":"down"}'::jsonb;
UPDATE site_settings SET payment=payment-'amount_protection_minutes';
-- Deleted reservations cannot be reconstructed safely after amount reuse.
UPDATE amount_reservations r SET release_after=o.expires_at+interval '24 hours'
FROM orders o WHERE r.order_id=o.id AND o.status='expired';
