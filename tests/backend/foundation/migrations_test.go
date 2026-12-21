package foundation

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"io/fs"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/pressly/goose/v3"
	"github.com/pressly/goose/v3/database"
	dbmigrate "vanillapay/internal/db/migrate"
	"vanillapay/internal/db/migrations"
	"vanillapay/tests/backend/testsupport"
)

func TestDB_ReadinessRequiresEveryEmbeddedMigration(t *testing.T) {
	db := testsupport.NewDatabase(t)
	app := db.NewApplication(t)
	ctx := t.Context()
	if err := app.Services.Jobs.Start(ctx); err != nil {
		t.Fatal(err)
	}
	defer func() {
		stopCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		if err := app.Services.Jobs.Stop(stopCtx); err != nil {
			t.Error(err)
		}
	}()
	if err := app.Ready(ctx); err != nil {
		t.Fatalf("fully migrated schema: %v", err)
	}
	var latest int64
	if err := db.Pool.QueryRow(ctx, `SELECT max(version_id) FROM goose_db_version WHERE is_applied`).Scan(&latest); err != nil {
		t.Fatal(err)
	}
	var previous int64
	if err := db.Pool.QueryRow(ctx, `SELECT max(version_id) FROM goose_db_version WHERE is_applied AND version_id < $1`, latest).Scan(&previous); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Pool.Exec(ctx, `UPDATE goose_db_version SET is_applied=false WHERE version_id=$1`, previous); err != nil {
		t.Fatal(err)
	}
	if app.Ready(ctx) == nil {
		t.Error("ready with an earlier embedded migration missing despite the latest being present")
	}
	if _, err := db.Pool.Exec(ctx, `UPDATE goose_db_version SET is_applied=true WHERE version_id=$1`, previous); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Pool.Exec(ctx, `UPDATE goose_db_version SET is_applied=false WHERE version_id=$1`, latest); err != nil {
		t.Fatal(err)
	}
	if app.Ready(ctx) == nil {
		t.Error("ready with the latest migration missing")
	}
	if _, err := db.Pool.Exec(ctx, `INSERT INTO goose_db_version(version_id,is_applied) VALUES ($1,true)`, latest+1); err != nil {
		t.Fatal(err)
	}
	if app.Ready(ctx) == nil {
		t.Error("a newer migration hid a missing intermediate migration")
	}
	if _, err := db.Pool.Exec(ctx, `UPDATE goose_db_version SET is_applied=true WHERE version_id=$1`, latest); err != nil {
		t.Fatal(err)
	}
	if err := app.Ready(ctx); err != nil {
		t.Fatalf("complete schema with an additional migration: %v", err)
	}
}

func TestDB_FoundationMigrationsAreRepeatableInAnIsolatedSchema(t *testing.T) {
	databaseURL := os.Getenv("TEST_DATABASE_URL")
	if databaseURL == "" {
		t.Skip("TEST_DATABASE_URL is not set")
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	admin, err := pgxpool.New(ctx, databaseURL)
	if err != nil {
		t.Fatal("open TEST_DATABASE_URL")
	}
	t.Cleanup(admin.Close) // Registered first so the schema cleanup below runs before closing.
	var schemaBytes [8]byte
	if _, err := rand.Read(schemaBytes[:]); err != nil {
		t.Fatal("generate test schema name")
	}
	schema := "vp_test_" + hex.EncodeToString(schemaBytes[:])
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+pgx.Identifier{schema}.Sanitize()); err != nil {
		t.Fatal("create isolated test schema")
	}
	t.Cleanup(func() {
		cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cleanupCancel()
		if _, err := admin.Exec(cleanupCtx, "DROP SCHEMA "+pgx.Identifier{schema}.Sanitize()+" CASCADE"); err != nil {
			t.Errorf("drop isolated test schema %s: %v", schema, err)
		}
	})

	schemaURL, err := url.Parse(databaseURL)
	if err != nil {
		t.Fatal("parse TEST_DATABASE_URL")
	}
	query := schemaURL.Query()
	query.Set("search_path", schema)
	schemaURL.RawQuery = query.Encode()

	if err := dbmigrate.Up(ctx, schemaURL.String()); err != nil {
		t.Fatalf("first migration up failed: %v", err)
	}
	t.Run("V03.B.r01/v01", func(t *testing.T) {
		var version int64
		if err := admin.QueryRow(ctx, "SELECT COALESCE(max(version_id),0) FROM "+pgx.Identifier{schema}.Sanitize()+".goose_db_version WHERE is_applied").Scan(&version); err != nil || version != 15 {
			t.Fatalf("empty isolated schema goose version=%d err=%v, want 15", version, err)
		}
	})
	migrationDB, err := sql.Open("pgx", schemaURL.String())
	if err != nil {
		t.Fatal("open isolated schema for down/up verification")
	}
	defer func() { _ = migrationDB.Close() }() // Cleanup must not replace the operation result.
	provider, err := goose.NewProvider(database.DialectPostgres, migrationDB, migrations.FS())
	if err != nil {
		t.Fatal("initialize isolated schema migration provider")
	}
	t.Run("V03.B.r02/v01", func(t *testing.T) {
		before := applicationCatalog(ctx, t, admin, schema)
		for _, kind := range []string{"constraint c ", "constraint f ", "constraint p ", "constraint u ", "index "} {
			if !catalogHasPrefix(before, kind) {
				t.Fatalf("first migration up produced no %q entries", strings.TrimSpace(kind))
			}
		}
		if _, err := provider.DownTo(ctx, 0); err != nil {
			t.Fatalf("down all application migrations: %v", err)
		}
		if remaining := applicationCatalog(ctx, t, admin, schema); len(remaining) != 0 {
			t.Fatalf("down to 0 left application constraints/indexes: %s", strings.Join(remaining, "\n"))
		}
		if _, err := provider.Up(ctx); err != nil {
			t.Fatalf("reapply all application migrations: %v", err)
		}
		after := applicationCatalog(ctx, t, admin, schema)
		if strings.Join(before, "\n") != strings.Join(after, "\n") {
			t.Fatalf("down/up changed application constraints/indexes\nbefore:\n%s\nafter:\n%s", strings.Join(before, "\n"), strings.Join(after, "\n"))
		}
	})
	t.Run("payment channels reject legacy rows before changing data", func(t *testing.T) {
		if _, err := provider.DownTo(ctx, 9); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `INSERT INTO plans(name_zh,price_cents,duration_days,channels) VALUES('legacy',100,1,ARRAY['alipay','qqpay'])`); err != nil {
			t.Fatal(err)
		}
		if _, err := provider.UpTo(ctx, 10); err == nil || !strings.Contains(err.Error(), "plans=1") {
			t.Fatalf("legacy plan must stop migration with row count: %v", err)
		}
		var legacy bool
		if err := migrationDB.QueryRowContext(ctx, `SELECT 'qqpay'=ANY(channels) FROM plans WHERE name_zh='legacy'`).Scan(&legacy); err != nil || !legacy {
			t.Fatalf("failed migration changed the legacy plan: legacy=%t err=%v", legacy, err)
		}
		if _, err := migrationDB.ExecContext(ctx, `UPDATE plans SET channels=ARRAY['alipay'] WHERE name_zh='legacy'`); err != nil {
			t.Fatal(err)
		}
		if _, err := provider.UpTo(ctx, 10); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `UPDATE plans SET channels=ARRAY['qqpay'] WHERE name_zh='legacy'`); err == nil {
			t.Fatal("migration did not enforce the two-channel plan constraint")
		}
		if _, err := migrationDB.ExecContext(ctx, `DELETE FROM plans WHERE name_zh='legacy'`); err != nil {
			t.Fatal(err)
		}
	})
	t.Run("risk controls upgrade and rollback", func(t *testing.T) {
		var before, after int64
		if err := migrationDB.QueryRowContext(ctx, `SELECT version FROM site_settings WHERE singleton`).Scan(&before); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `INSERT INTO plans(name_zh,price_cents,duration_days,channels) VALUES('pre-risk',100,1,ARRAY['alipay'])`); err != nil {
			t.Fatal(err)
		}
		if _, err := provider.UpTo(ctx, 11); err != nil {
			t.Fatal(err)
		}
		var defaults, oldPlanUnrestricted bool
		if err := migrationDB.QueryRowContext(ctx, `SELECT version, risk='{"ip_daily_order_limit":0,"ip_blacklist":[],"name_block_words":[],"checkout_turnstile_enabled":false}'::jsonb FROM site_settings WHERE singleton`).Scan(&after, &defaults); err != nil || after != before || !defaults {
			t.Fatalf("version before=%d after=%d defaults=%t err=%v", before, after, defaults, err)
		}
		if err := migrationDB.QueryRowContext(ctx, `SELECT min_order_cents IS NULL AND max_order_cents IS NULL AND daily_limit_cents IS NULL FROM plans WHERE name_zh='pre-risk'`).Scan(&oldPlanUnrestricted); err != nil || !oldPlanUnrestricted {
			t.Fatalf("old plan unrestricted=%t err=%v", oldPlanUnrestricted, err)
		}
		for _, statement := range []string{
			`UPDATE plans SET min_order_cents=2,max_order_cents=1 WHERE name_zh='pre-risk'`,
			`UPDATE plans SET daily_limit_cents=1000000000 WHERE name_zh='pre-risk'`,
		} {
			if _, err := migrationDB.ExecContext(ctx, statement); err == nil {
				t.Fatalf("invalid plan limit accepted: %s", statement)
			}
		}
		if _, err := provider.DownTo(ctx, 10); err != nil {
			t.Fatal(err)
		}
		var rolledBack bool
		if err := migrationDB.QueryRowContext(ctx, `SELECT to_regclass('merchant_notify_domains') IS NULL AND NOT to_jsonb(s) ? 'risk' AND NOT to_jsonb(p) ? 'min_order_cents' FROM site_settings s CROSS JOIN plans p WHERE s.singleton AND p.name_zh='pre-risk'`).Scan(&rolledBack); err != nil || !rolledBack {
			t.Fatalf("risk controls rollback=%t err=%v", rolledBack, err)
		}
	})
	t.Run("turnstile upgrade", func(t *testing.T) {
		for _, configured := range []bool{true, false} {
			if _, err := provider.DownTo(ctx, 6); err != nil {
				t.Fatal(err)
			}
			if _, err := migrationDB.ExecContext(ctx, `UPDATE site_settings SET security=security || '{"turnstile_site_key":"widget","allowed_hostname":"old.example.test"}'::jsonb`); err != nil {
				t.Fatal(err)
			}
			if configured {
				if _, err := migrationDB.ExecContext(ctx, `INSERT INTO secret_settings(name,encrypted_value) VALUES('turnstile_secret',$1)`, []byte{1}); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := provider.UpTo(ctx, 7); err != nil {
				t.Fatal(err)
			}
			var enabled bool
			var legacyHost string
			if err := migrationDB.QueryRowContext(ctx, `SELECT (security->>'turnstile_enabled')::boolean, COALESCE(security->>'allowed_hostname','') FROM site_settings`).Scan(&enabled, &legacyHost); err != nil || enabled != configured || legacyHost != "old.example.test" {
				t.Fatalf("configured=%t enabled=%t legacy=%q err=%v", configured, enabled, legacyHost, err)
			}
			if _, err := migrationDB.ExecContext(ctx, `DELETE FROM secret_settings WHERE name='turnstile_secret'`); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := provider.DownTo(ctx, 6); err != nil {
			t.Fatal(err)
		}
		var legacyHost string
		var hasEnabled bool
		if err := migrationDB.QueryRowContext(ctx, `SELECT security->>'allowed_hostname', security ? 'turnstile_enabled' FROM site_settings`).Scan(&legacyHost, &hasEnabled); err != nil || legacyHost != "old.example.test" || hasEnabled {
			t.Fatalf("down to 6 lost the legacy hostname: %q enabled-key=%t err=%v", legacyHost, hasEnabled, err)
		}
		if _, err := provider.UpTo(ctx, 7); err != nil {
			t.Fatal(err)
		}
	})
	t.Run("V03.B.r05/v01", func(t *testing.T) {
		if err := dbmigrate.Up(ctx, schemaURL.String()); err != nil {
			t.Fatalf("repeat application and River migration up: %v", err)
		}
		var riverJobExists bool
		if err := admin.QueryRow(ctx, "SELECT to_regclass($1) IS NOT NULL", schema+".river_job").Scan(&riverJobExists); err != nil || !riverJobExists {
			t.Fatalf("River job table is absent from the same isolated DB schema: present=%t err=%v", riverJobExists, err)
		}
	})
	t.Run("V03.B.r05/v02", func(t *testing.T) {
		entries, err := fs.ReadDir(migrations.FS(), ".")
		if err != nil {
			t.Fatal("list embedded application migrations")
		}
		for _, entry := range entries {
			if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".sql") {
				continue
			}
			source, err := fs.ReadFile(migrations.FS(), entry.Name())
			if err != nil {
				t.Fatalf("read embedded migration %s: %v", entry.Name(), err)
			}
			if strings.Contains(strings.ToLower(string(source)), "create table river_job") {
				t.Fatalf("application migration %s conflicts with River-owned table", entry.Name())
			}
		}
	})
	t.Run("footer description upgrade and rollback", func(t *testing.T) {
		testFooterDescriptionMigration(t, ctx, migrationDB, provider)
	})
	t.Run("SEO settings upgrade and rollback", func(t *testing.T) {
		if _, err := provider.UpTo(ctx, 13); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `UPDATE site_settings SET version=55, site=site || '{"site_name":"Existing Brand","logo_asset_id":"legacy-logo"}'::jsonb`); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `INSERT INTO media_assets(id,kind,file_path,sha256,mime) VALUES ('legacy-logo','logo','assets/legacy.png',$1,'image/png')`, []byte{1}); err != nil {
			t.Fatal(err)
		}
		if _, err := provider.UpTo(ctx, 14); err != nil {
			t.Fatal(err)
		}
		var preserved bool
		err := migrationDB.QueryRowContext(ctx, `SELECT version=55 AND site->>'site_name'='Existing Brand' AND site->>'logo_asset_id'='legacy-logo' AND seo='{"title":{"zh_CN":"","en":""},"description":{"zh_CN":"","en":""},"canonical_origin":"","cover_asset_id":null}'::jsonb FROM site_settings`).Scan(&preserved)
		if err != nil || !preserved {
			t.Fatalf("SEO upgrade did not preserve old settings: %v", err)
		}
		if _, err := migrationDB.ExecContext(ctx, `INSERT INTO media_assets(id,kind,file_path,sha256,mime) VALUES ('seo-cover','seo_cover','assets/cover.png',$1,'image/png')`, []byte{1}); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `UPDATE media_assets SET channel='alipay' WHERE id='seo-cover'`); err == nil {
			t.Fatal("SEO cover accepted a payment channel")
		}
		if _, err := provider.DownTo(ctx, 13); err != nil {
			t.Fatal(err)
		}
		err = migrationDB.QueryRowContext(ctx, `SELECT NOT to_jsonb(s) ? 'seo' AND version=55 AND EXISTS(SELECT 1 FROM media_assets WHERE id='legacy-logo') AND NOT EXISTS(SELECT 1 FROM media_assets WHERE id='seo-cover') FROM site_settings s`).Scan(&preserved)
		if err != nil || !preserved {
			t.Fatalf("SEO rollback did not preserve old media and settings: %v", err)
		}
	})

	t.Run("amount protection upgrade", func(t *testing.T) {
		if _, err := provider.UpTo(ctx, 14); err != nil {
			t.Fatal(err)
		}
		if _, err := migrationDB.ExecContext(ctx, `UPDATE site_settings SET version=56,payment=payment || '{"max_ttl_seconds":7200}'::jsonb;
			INSERT INTO merchants(username,username_normalized,email,email_normalized,pid,password_hash,key_cipher)
			VALUES('reservation','reservation','reservation@example.test','reservation@example.test','1234567891234567','hash','\x01');
			WITH samples(trade,status,reason,cents,expires,updated) AS (VALUES
			 ('timeout-recent','expired','timeout',101,now()-interval '1 minute',now()),
			 ('cancelled-recent','expired','cancelled',102,now()+interval '1 hour',now()-interval '1 minute'),
			 ('banned-old','expired','banned',103,now()+interval '1 hour',now()-interval '10 minutes'),
			 ('timeout-old','expired','timeout',104,now()-interval '10 minutes',now()),
			 ('paid','paid',NULL,105,now(),now()),('refunded','refunded',NULL,106,now(),now()),
			 ('pending','pending',NULL,107,now()+interval '1 hour',now()) ), inserted AS (
			 INSERT INTO orders(trade_no,merchant_id,out_trade_no,purpose,protocol,name,original_cents,actual_cents,channel,status,expire_reason,expires_at,updated_at,paid_at,refunded_at)
			 SELECT trade,m.id,trade,'external','v1','sample',cents,cents,'alipay',status,reason,expires,updated,
			 CASE WHEN status IN ('paid','refunded') THEN now() END,CASE WHEN status='refunded' THEN now() END FROM samples CROSS JOIN merchants m WHERE m.username='reservation' RETURNING *)
			INSERT INTO amount_reservations(merchant_id,channel,actual_cents,order_id,release_after)
			SELECT merchant_id,channel,actual_cents,id,CASE WHEN status<>'pending' THEN expires_at+interval '24 hours' END FROM inserted`); err != nil {
			t.Fatal(err)
		}
		if _, err := provider.UpTo(ctx, 15); err != nil {
			t.Fatal(err)
		}
		var valid bool
		err := migrationDB.QueryRowContext(ctx, `SELECT version=56 AND payment->>'amount_protection_minutes'='5' AND payment->>'max_ttl_seconds'='7200'
			AND (SELECT count(*) FROM amount_reservations)=3
			AND (SELECT count(*) FROM amount_reservations r JOIN orders o ON r.order_id=o.id WHERE
			 (o.trade_no='timeout-recent' AND r.release_after=o.expires_at+interval '5 minutes') OR
			 (o.trade_no='cancelled-recent' AND r.release_after=o.updated_at+interval '5 minutes') OR
			 (o.trade_no='pending' AND r.release_after IS NULL))=3
			AND (SELECT count(*) FROM orders WHERE name='sample')=7 FROM site_settings`).Scan(&valid)
		if err != nil || !valid {
			t.Fatalf("amount protection migration state valid=%t err=%v", valid, err)
		}
		if _, err := provider.DownTo(ctx, 14); err != nil {
			t.Fatal(err)
		}
		err = migrationDB.QueryRowContext(ctx, `SELECT NOT payment ? 'amount_protection_minutes' AND version=56 FROM site_settings`).Scan(&valid)
		if err != nil || !valid {
			t.Fatalf("amount protection rollback valid=%t err=%v", valid, err)
		}
	})

}

func testFooterDescriptionMigration(t *testing.T, ctx context.Context, db *sql.DB, provider *goose.Provider) {
	t.Helper()
	source, err := fs.ReadFile(migrations.FS(), "00009_footer_text_i18n.sql")
	if err != nil {
		t.Fatal(err)
	}
	up, _, found := strings.Cut(string(source), "-- +goose Down")
	if !found {
		t.Fatal("footer migration has no down section")
	}
	const version = 42
	const legacy = `{"items":[{"id":"first","text":"原说明\n第二行","sort":2},{"id":"second","text":{"zh_CN":"已转换","en":"Already migrated"},"sort":1},{"id":"third","text":""}],"terms":{"zh_CN":"条款","en":"Terms"}}`
	const bilingual = `{"items":[{"id":"first","text":{"zh_CN":"原说明\n第二行","en":""},"sort":2},{"id":"second","text":{"zh_CN":"已转换","en":"Already migrated"},"sort":1},{"id":"third","text":{"zh_CN":"","en":""}}],"terms":{"zh_CN":"条款","en":"Terms"}}`
	const rolledBack = `{"items":[{"id":"first","text":"原说明\n第二行","sort":2},{"id":"second","text":"已转换","sort":1},{"id":"third","text":""}],"terms":{"zh_CN":"条款","en":"Terms"}}`
	for _, tc := range []struct{ name, before, afterUp, afterDown string }{
		{"mixed formats", legacy, bilingual, rolledBack},
		{"null items", `{"items":null}`, `{"items":null}`, `{"items":null}`},
		{"missing items", `{}`, `{}`, `{}`},
		{"empty items", `{"items":[]}`, `{"items":[]}`, `{"items":[]}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := provider.DownTo(ctx, 8); err != nil {
				t.Fatal(err)
			}
			if _, err := db.ExecContext(ctx, `UPDATE site_settings SET footer_legal=$1::jsonb, version=$2`, tc.before, version); err != nil {
				t.Fatal(err)
			}
			assertFooter := func(want string) {
				t.Helper()
				var footer string
				var matches bool
				var gotVersion int
				err := db.QueryRowContext(ctx, `SELECT footer_legal, footer_legal=$1::jsonb, version FROM site_settings`, want).Scan(&footer, &matches, &gotVersion)
				if err != nil || !matches || gotVersion != version {
					t.Fatalf("footer=%s, want %s; version=%d, want %d; err=%v", footer, want, gotVersion, version, err)
				}
			}
			if _, err := provider.UpTo(ctx, 9); err != nil {
				t.Fatal(err)
			}
			assertFooter(tc.afterUp)
			// Execute Up SQL directly so Goose's version tracking cannot mask a non-idempotent statement.
			if _, err := db.ExecContext(ctx, up); err != nil {
				t.Fatal(err)
			}
			assertFooter(tc.afterUp)
			if _, err := provider.DownTo(ctx, 8); err != nil {
				t.Fatal(err)
			}
			assertFooter(tc.afterDown)
		})
	}
}

// applicationCatalog lists every constraint and index definition on the
// application tables of schema; River and goose bookkeeping tables are excluded.
func applicationCatalog(ctx context.Context, t *testing.T, admin *pgxpool.Pool, schema string) []string {
	t.Helper()
	rows, err := admin.Query(ctx, `
SELECT 'constraint ' || c.contype::text || ' ' || r.relname::text || '.' || c.conname::text || ' ' || pg_get_constraintdef(c.oid)
FROM pg_constraint c JOIN pg_class r ON r.oid = c.conrelid
WHERE c.connamespace = $1::text::regnamespace AND r.relname NOT LIKE 'river%' AND r.relname <> 'goose_db_version'
UNION ALL
SELECT 'index ' || i.tablename::text || '.' || i.indexname::text || ' ' || replace(i.indexdef, quote_ident($1::text) || '.', '')
FROM pg_indexes i
WHERE i.schemaname = $1::text AND i.tablename NOT LIKE 'river%' AND i.tablename <> 'goose_db_version'
ORDER BY 1`, schema)
	if err != nil {
		t.Fatalf("read application constraints/indexes: %v", err)
	}
	entries, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		t.Fatalf("collect application constraints/indexes: %v", err)
	}
	return entries
}

func catalogHasPrefix(entries []string, prefix string) bool {
	for _, entry := range entries {
		if strings.HasPrefix(entry, prefix) {
			return true
		}
	}
	return false
}
