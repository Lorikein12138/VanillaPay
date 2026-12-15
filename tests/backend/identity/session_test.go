package identity

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"vanillapay/internal/auth"
	"vanillapay/internal/httpx"
	"vanillapay/tests/backend/testsupport"
)

func TestHTTP_EmailCodeUsesAuthenticatedMerchantWithoutRereadingSession(t *testing.T) {
	db := testsupport.NewDatabase(t)
	merchantID, _ := db.SeedMerchant(t)
	f := testsupport.NewHTTPFixture(t, db)
	if _, err := db.Pool.Exec(t.Context(), `INSERT INTO sessions(token_hash,csrf_hash,role,subject_id,expires_at) VALUES($1,$2,'merchant',$3,$4)`,
		auth.HashOpaque("test-session"), auth.HashOpaque("test-csrf"), merchantID, db.Clock.Now().Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	handler := (&auth.Handler{Service: f.App.Services.Auth, SecureCookies: true}).Routes()
	protected := httpx.RequireMerchant(f.App.Services.Auth, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Make a second session lookup fail after the real middleware has verified the request.
		if _, err := db.Pool.Exec(t.Context(), `ALTER TABLE sessions RENAME TO unavailable_sessions`); err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, r)
	}))
	req := httptest.NewRequest(http.MethodPost, "https://pay.example.test/auth/email-codes",
		strings.NewReader(`{"purpose":"change_email_new","email":"owner@example.test"}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", "https://pay.example.test")
	req.Header.Set("X-CSRF-Token", "test-csrf")
	req.AddCookie(&http.Cookie{Name: "__Host-vp_merchant", Value: "test-session"})
	res := httptest.NewRecorder()
	protected.ServeHTTP(res, req)
	assertIdentityResponse(t, res, http.StatusOK, "authenticated email code")
	var subject int64
	if err := db.Pool.QueryRow(t.Context(), `SELECT subject_id FROM email_codes WHERE subject_role='merchant'`).Scan(&subject); err != nil || subject != merchantID {
		t.Fatalf("email code subject=%d want=%d err=%v", subject, merchantID, err)
	}
}

func TestHTTP_SessionReadFailuresDoNotInvalidateCredentials(t *testing.T) {
	db := testsupport.NewDatabase(t)
	merchantID, _ := db.SeedMerchant(t)
	f := testsupport.NewHTTPFixture(t, db)
	headers := http.Header{"Cookie": {"__Host-vp_merchant=test-session"}}
	check := func(t *testing.T, status int, code string) {
		t.Helper()
		for _, path := range []string{"/api/v1/merchant/me", "/api/v1/merchant/orders"} {
			res := f.RequestWithHeaders(t, http.MethodGet, path, nil, "guest", headers)
			if res.Code != status {
				t.Errorf("%s: status=%d want=%d", path, res.Code, status)
			}
			if code != "" {
				assertIdentityError(t, res, code, path)
			}
			if status == 500 && (strings.Contains(res.Body.String(), "sessions") || strings.Contains(res.Body.String(), "merchants")) {
				t.Errorf("%s leaked database details", path)
			}
		}
	}
	check(t, 401, "UNAUTHENTICATED")
	expires := db.Clock.Now().Add(time.Hour).Truncate(time.Microsecond)
	if _, err := db.Pool.Exec(t.Context(), `INSERT INTO sessions(token_hash,csrf_hash,role,subject_id,expires_at) VALUES($1,$2,'merchant',$3,$4)`,
		auth.HashOpaque("test-session"), auth.HashOpaque("test-csrf"), merchantID, expires); err != nil {
		t.Fatal(err)
	}
	check(t, 200, "")
	for _, table := range []string{"sessions", "merchants"} {
		t.Run(table, func(t *testing.T) {
			if _, err := db.Pool.Exec(t.Context(), "ALTER TABLE "+table+" RENAME TO unavailable"); err != nil {
				t.Fatal(err)
			}
			defer func() {
				if _, err := db.Pool.Exec(t.Context(), "ALTER TABLE unavailable RENAME TO "+table); err != nil {
					t.Error(err)
				}
			}()
			check(t, 500, "INTERNAL_ERROR")
		})
	}
	check(t, 200, "")
	db.Clock.Set(expires)
	check(t, 401, "UNAUTHENTICATED")
	db.Clock.Set(expires.Add(-time.Minute))
	if _, err := db.Pool.Exec(t.Context(), `UPDATE sessions SET subject_id=-1`); err != nil {
		t.Fatal(err)
	}
	check(t, 401, "UNAUTHENTICATED")
}
