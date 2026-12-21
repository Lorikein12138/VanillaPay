-- +goose Up
ALTER TABLE site_settings
    ADD COLUMN seo jsonb NOT NULL DEFAULT '{"title":{"zh_CN":"","en":""},"description":{"zh_CN":"","en":""},"canonical_origin":"","cover_asset_id":null}'::jsonb;
ALTER TABLE media_assets DROP CONSTRAINT media_assets_kind_check, DROP CONSTRAINT media_assets_check,
    ADD CONSTRAINT media_assets_kind_check CHECK (kind IN ('qr', 'logo', 'favicon', 'seo_cover')),
    ADD CONSTRAINT media_assets_check CHECK ((kind = 'qr' AND owner_merchant_id IS NOT NULL AND channel IS NOT NULL AND qr_payload_cipher IS NOT NULL)
        OR kind = 'logo' OR (kind IN ('favicon', 'seo_cover') AND owner_merchant_id IS NULL AND channel IS NULL AND qr_payload_cipher IS NULL));

-- +goose Down
ALTER TABLE site_settings DROP COLUMN seo;
DELETE FROM media_assets WHERE kind = 'seo_cover';
ALTER TABLE media_assets DROP CONSTRAINT media_assets_kind_check, DROP CONSTRAINT media_assets_check,
    ADD CONSTRAINT media_assets_kind_check CHECK (kind IN ('qr', 'logo', 'favicon')),
    ADD CONSTRAINT media_assets_check CHECK ((kind = 'qr' AND owner_merchant_id IS NOT NULL AND channel IS NOT NULL AND qr_payload_cipher IS NOT NULL)
        OR kind = 'logo' OR (kind = 'favicon' AND owner_merchant_id IS NULL AND channel IS NULL AND qr_payload_cipher IS NULL));
