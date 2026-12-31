// Browser-test server: production router/services and PostgreSQL, with only
// Siteverify redirected to a local HTTP fixture. Never compiled into cmd/server.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/pquerna/otp/totp"
	"vanillapay/internal/app"
	"vanillapay/internal/auth"
	"vanillapay/internal/config"
	dbmigrate "vanillapay/internal/db/migrate"
	"vanillapay/internal/httpx"
	"vanillapay/internal/platform"
	"vanillapay/internal/settings"
	"vanillapay/internal/turnstile"
)

type localSiteverify struct{ target *url.URL }

func (s localSiteverify) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.URL.Host != "challenges.cloudflare.com" || r.URL.Path != "/turnstile/v0/siteverify" {
		return nil, errors.New("unexpected external request in browser tests")
	}
	clone := r.Clone(r.Context())
	clone.URL.Scheme, clone.URL.Host = s.target.Scheme, s.target.Host
	clone.Host = s.target.Host
	return http.DefaultTransport.RoundTrip(clone)
}

func main() {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	if err := run(ctx); err != nil {
		log.Fatal("browser-test server failed") // Never log database URLs or fixture credentials.
	}
}

func run(ctx context.Context) error {
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	host, _, err := net.SplitHostPort(cfg.ListenAddr)
	if err != nil || (host != "localhost" && host != "127.0.0.1") || cfg.AppEnv != "development" {
		return errors.New("browser-test server requires a development loopback address")
	}
	if err := dbmigrate.Up(ctx, cfg.DatabaseURL); err != nil {
		return err
	}
	pool, err := pgxpool.New(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer pool.Close()
	secret, err := platform.RandomToken(rand.Reader, 32)
	if err != nil {
		return err
	}
	token, err := platform.RandomToken(rand.Reader, 32)
	if err != nil {
		return err
	}
	publicURL, err := url.Parse(cfg.PublicBaseURL)
	if err != nil {
		return err
	}
	var usedTokens sync.Map
	siteverify := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if err := r.ParseForm(); err != nil {
			http.Error(w, "invalid form", http.StatusBadRequest)
			return
		}
		response, action, fresh := r.PostForm.Get("response"), "login", true
		parts := strings.SplitN(response, ":", 3)
		if len(parts) == 3 {
			response, action = parts[0], parts[1]
			_, used := usedTokens.LoadOrStore(r.PostForm.Get("response"), true)
			fresh = !used && parts[2] != "" && (action == "login" || action == "register" || action == "reset_password" || action == "settings_security" || action == "checkout")
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"success": r.PostForm.Get("secret") == secret && response == token && fresh, "action": action, "hostname": publicURL.Hostname()})
	}))
	defer siteverify.Close()
	target, err := url.Parse(siteverify.URL)
	if err != nil {
		return err
	}
	inbox := &browserInbox{codes: make(map[string]string)}
	verifier := turnstile.Siteverify{Client: &http.Client{Transport: localSiteverify{target: target}, Timeout: 5 * time.Second}}
	application, err := app.NewWithDependencies(ctx, cfg, app.Dependencies{Mailer: inbox, Turnstile: verifier, DatabaseFactory: func(context.Context, config.Config) (app.Database, error) { return pool, nil }})
	if err != nil {
		return err
	}
	defer func() { _ = application.Close() }() // Cleanup must not replace a startup or serve error.
	value, err := json.Marshal(map[string]any{"turnstile_site_key": token, "turnstile_secret": secret, "turnstile_enabled": true, "turnstile_token": token + ":settings_security:seed", "restrict_email_domains": false, "registration_review": false, "email_domains": []string{}, "ban_contact": map[string]string{"zh_CN": "请联系平台管理员", "en": "Contact the platform administrator"}})
	if err != nil {
		return err
	}
	var version int64
	if err := pool.QueryRow(ctx, `SELECT version FROM site_settings WHERE singleton=true`).Scan(&version); err != nil {
		return err
	}
	if _, err := application.Services.Settings.UpdateGroup(ctx, platform.Actor{Role: "admin"}, "security", settings.UpdateGroup{ExpectedVersion: version, Value: value}); err != nil {
		return err
	}
	// Registration records a foreign key to published legal revisions. Seed only
	// this disposable E2E database; production publication remains an admin action.
	if _, err := pool.Exec(ctx, `INSERT INTO legal_versions(kind,revision,content,published_at) VALUES
		('terms',1,'{"zh_CN":"测试服务条款\n仅用于浏览器测试。","en":"Browser test terms."}',now()),
		('privacy',1,'{"zh_CN":"测试隐私政策\n仅用于浏览器测试。","en":"Browser test privacy policy."}',now())
		ON CONFLICT (kind,revision) DO NOTHING`); err != nil {
		return err
	}
	// Seed the bilingual footer and mirror the legal revisions so the browser
	// test can restore the whole group via PUT.
	if _, err := pool.Exec(ctx, `UPDATE site_settings SET footer_legal = footer_legal || jsonb_build_object(
		'items', '[{"id":"browser-help","label":{"zh_CN":"帮助中心","en":"Help center"},
			"text":{"zh_CN":"查看收款与接入指南。\n工作日提供支持。","en":"Read the payment and integration guides.\nSupport is available on weekdays."},
			"url":null,"enabled":true,"sort":0}]'::jsonb,
		'terms', (SELECT content FROM legal_versions WHERE kind='terms' AND revision=1),
		'privacy', (SELECT content FROM legal_versions WHERE kind='privacy' AND revision=1))
		WHERE singleton AND footer_legal #>> '{terms,zh_CN}' = '' AND footer_legal #>> '{privacy,zh_CN}' = ''`); err != nil {
		return err
	}
	mux := http.NewServeMux()
	inbox.register(mux)
	mux.HandleFunc("POST /__e2e/merchant", func(w http.ResponseWriter, r *http.Request) {
		var flags struct {
			TOTP          bool   `json:"totp,omitempty"`
			Banned        bool   `json:"banned,omitempty"`
			BanReason     string `json:"ban_reason,omitempty"`
			PendingReview bool   `json:"pending_review,omitempty"`
		}
		if platform.DecodeJSONBody(w, r, 1024, &flags) != nil {
			http.Error(w, "invalid fixture options", http.StatusBadRequest)
			return
		}
		fixture, err := seedMerchant(r.Context(), pool, cfg.EncryptionKey, flags.TOTP, flags.Banned, flags.BanReason)
		if err != nil {
			http.Error(w, "merchant fixture failed", http.StatusInternalServerError)
			return
		}
		if flags.PendingReview {
			if _, err := pool.Exec(r.Context(), `UPDATE merchants SET approval_state='pending' WHERE pid=$1`, fixture["pid"]); err != nil {
				http.Error(w, "merchant review fixture failed", http.StatusInternalServerError)
				return
			}
		}
		fixture["turnstileToken"] = token
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(fixture)
	})
	registerOverviewFixtures(mux, pool)
	registerSubscriptionFixtures(mux, pool, cfg.EncryptionKey)
	registerCheckoutFixtures(mux, pool, cfg.EncryptionKey, cfg.DataDir)
	registerConsoleFixtures(mux, pool, cfg.EncryptionKey, application.Services.Auth, token)
	mux.Handle("/", httpx.NewRouter(application))
	return application.Start(ctx, mux)
}

func seedMerchant(ctx context.Context, pool *pgxpool.Pool, key [32]byte, factor, banned bool, banReason string) (map[string]string, error) {
	if banReason == "" {
		banReason = "Browser test restriction"
	}
	var random [32]byte
	if _, err := rand.Read(random[:]); err != nil {
		return nil, err
	}
	username := "browser_" + hex.EncodeToString(random[:8])
	password, err := platform.RandomToken(rand.Reader, 32)
	if err != nil {
		return nil, err
	}
	hash, err := auth.HashPassword(password, rand.Reader)
	if err != nil {
		return nil, err
	}
	pidNumber, err := rand.Int(rand.Reader, big.NewInt(1_000_000_000_000_000))
	if err != nil {
		return nil, err
	}
	pid := fmt.Sprintf("8%015d", pidNumber.Int64())
	cipher, err := platform.Encrypt(key[:], []byte(hex.EncodeToString(random[:])), rand.Reader)
	if err != nil {
		return nil, err
	}
	var totpCipher []byte
	var seed string
	if factor {
		otp, err := totp.Generate(totp.GenerateOpts{Issuer: "Browser test", AccountName: username, Rand: rand.Reader})
		if err != nil {
			return nil, err
		}
		seed = otp.Secret()
		totpCipher, err = platform.Encrypt(key[:], []byte(seed), rand.Reader)
		if err != nil {
			return nil, err
		}
	}
	tx, err := pool.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	// Serialize with announcement fixtures so parallel browser tests never see
	// another merchant's test-only popup, including merchants created later.
	if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock(710061)`); err != nil {
		return nil, err
	}
	var merchantID int64
	err = tx.QueryRow(ctx, `INSERT INTO merchants(username,username_normalized,email,email_normalized,pid,password_hash,key_cipher,totp_cipher,banned_at,ban_reason) VALUES($1,$1,$2,$2,$3,$4,$5,$6,CASE WHEN $7 THEN now() END,CASE WHEN $7 THEN $8 END) RETURNING id`, username, username+"@example.test", pid, hash, cipher, totpCipher, banned, banReason).Scan(&merchantID)
	if err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO announcement_reads(merchant_id,announcement_id,revision) SELECT $1,id,revision FROM announcements ON CONFLICT DO NOTHING`, merchantID); err != nil {
		return nil, err
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, err
	}
	return map[string]string{"username": username, "password": password, "pid": pid, "totpSeed": seed}, nil
}
