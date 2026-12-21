package httpx

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/fstest"

	"vanillapay/internal/webassets"
)

func TestSEORestrictedHeadersAndRobots(t *testing.T) {
	router := newTestRouter(t, nil)
	for _, path := range []string{"/api/v1/unknown", "/api.php", "/health/live", "/downloads/unknown"} {
		response := httptest.NewRecorder()
		router.ServeHTTP(response, httptest.NewRequest(http.MethodGet, path, nil))
		if response.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
			t.Errorf("%s robots tag = %q", path, response.Header().Get("X-Robots-Tag"))
		}
	}
	response := httptest.NewRecorder()
	router.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/robots.txt", nil))
	if response.Code != 200 || !strings.Contains(response.Body.String(), "Disallow: /api") || strings.Contains(response.Body.String(), "Disallow: /pay/") {
		t.Fatalf("robots.txt status=%d body=%q", response.Code, response.Body.String())
	}
}

func TestSEOMediaAuthenticationFailureHasNoindex(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/media/private-asset", nil)
	req.AddCookie(&http.Cookie{Name: "__Host-vp_merchant", Value: "expired-session"})
	response := httptest.NewRecorder()
	newTestRouter(t, nil).ServeHTTP(response, req)
	if response.Code != http.StatusUnauthorized || !strings.Contains(response.Body.String(), "UNAUTHENTICATED") || response.Header().Get("X-Robots-Tag") != noindex {
		t.Fatalf("media authentication status=%d robots=%q body=%s", response.Code, response.Header().Get("X-Robots-Tag"), response.Body.String())
	}
}

func TestSEOStaticRouteCaseCompatibility(t *testing.T) {
	assets := fstest.MapFS{
		"index.html":         &fstest.MapFile{Data: []byte(`<html lang="zh-CN"><head><title>VanillaPay</title></head><body>SPA</body></html>`)},
		"assets/CaseFile.js": &fstest.MapFile{Data: []byte("static asset")},
	}
	handler := webassets.SPAHandler(assets, (seoHandler{}).index)
	for _, tc := range []struct {
		path, location, robots string
		status                 int
	}{
		{path: "/LOGIN", status: 200, robots: noindex},
		{path: "/Console/SEO", status: 200, robots: noindex},
		{path: "/ORDERS/TradeABC", status: 200, robots: noindex},
		{path: "/CONSOLE/Merchants/MerchantABC", status: 200, robots: noindex},
		{path: "/PAY/TradeABC", status: 200, robots: noindex},
		{path: "/LEGAL/terms?lang=en&lang=zh-CN", status: 301, location: "/legal/terms?lang=en"},
		{path: "/Legal/privacy/?lang=zh-CN", status: 301, location: "/legal/privacy"},
		{path: "/LEGAL/TERMS", status: 404, robots: noindex},
		{path: "/CONSOLE/Unknown", status: 404, robots: noindex},
		{path: "/INDEX.HTML?lang=en", status: 404},
		{path: "/API/v1/public/config", status: 404},
		{path: "/SUBMIT.PHP", status: 404},
		{path: "/assets/CaseFile.js", status: 200},
		{path: "/assets/casefile.js", status: 404},
	} {
		t.Run(tc.path, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, tc.path, nil)
			res := httptest.NewRecorder()
			handler.ServeHTTP(res, req)
			if res.Code != tc.status || res.Header().Get("Location") != tc.location || res.Header().Get("X-Robots-Tag") != tc.robots {
				t.Fatalf("status=%d location=%q robots=%q, want %d %q %q", res.Code, res.Header().Get("Location"), res.Header().Get("X-Robots-Tag"), tc.status, tc.location, tc.robots)
			}
			if req.URL.Path != strings.Split(tc.path, "?")[0] {
				t.Fatalf("request path changed to %q", req.URL.Path)
			}
		})
	}
}
