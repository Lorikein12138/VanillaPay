package httpx

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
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
