package settings

import (
	"encoding/json"
	"testing"
)

func TestSEOGroupValidation(t *testing.T) {
	for _, origin := range []string{"", "https://pay.example.test", "HTTPS://pay.example.test/", "https://192.0.2.1", "https://example.0xtech"} {
		raw, _ := json.Marshal(map[string]any{"title": LanguageText{ZhCN: "站点"}, "description": LanguageText{En: "Pay"}, "canonical_origin": origin, "cover_asset_id": nil})
		if _, _, err := ValidateGroup("seo", raw); err != nil {
			t.Errorf("valid origin %q rejected: %v", origin, err)
		}
	}
	for _, origin := range []string{"http://pay.example.test", "https://pay.example.test/path", "https://user@pay.example.test", "https://pay.example.test?", "https://pay.example.test/#fragment", "https://pay.example.test:0", "https://pay.example.test:99999", "https://4294967296", "https://example.4294967296", "https://999999999999", "https://example.0xffffffffffff"} {
		raw, _ := json.Marshal(map[string]any{"title": LanguageText{}, "description": LanguageText{}, "canonical_origin": origin, "cover_asset_id": nil})
		if _, _, err := ValidateGroup("seo", raw); err == nil {
			t.Errorf("invalid origin %q accepted", origin)
		}
	}
}

func TestSEOOriginNormalization(t *testing.T) {
	for raw, want := range map[string]string{
		"https://EXAMPLE.test:443/":     "https://example.test",
		"https://[0:0:0:0:0:0:0:1]:443": "https://[::1]",
		"https://例子.中国":                 "https://xn--fsqu00a.xn--fiqs8s",
		"http://localhost:8080":         "http://localhost:8080",
	} {
		if got, ok := normalizeOrigin(raw, true); !ok || got != want {
			t.Errorf("normalize %q = %q (%t), want %q", raw, got, ok, want)
		}
	}
	for _, raw := range []string{"http://external.example.test", "https://[invalid]", "https://2130706433", "https://example.test/%2F"} {
		if _, ok := normalizeOrigin(raw, true); ok {
			t.Errorf("accepted invalid origin %q", raw)
		}
	}
}

func TestSEOHomeDestinationRejectsSelfRedirects(t *testing.T) {
	for _, target := range []string{"https://pay.example.test", "https://pay.example.test:443/index.html?lang=en", "https://canonical.example.test/./", "https://canonical.example.test/a/../index.html"} {
		if got := HomeDestination(HomeGroupRequest{Mode: "url", URL: &target}, "https://pay.example.test", "https://canonical.example.test"); got != "" {
			t.Errorf("self redirect accepted: %s", got)
		}
	}
	target := "https://canonical.example.test/welcome?lang=en"
	if got := HomeDestination(HomeGroupRequest{Mode: "url", URL: &target}, "https://canonical.example.test"); got != target {
		t.Fatalf("external home destination = %s", got)
	}
}

func TestSEOHomeDestinationRejectsInvalidNumericHosts(t *testing.T) {
	for _, target := range []string{"https://4294967296/welcome", "https://example.4294967296", "https://999999999999", "https://example.0xffffffffffff"} {
		if got := HomeDestination(HomeGroupRequest{Mode: "url", URL: &target}); got != "" {
			t.Errorf("invalid numeric host accepted: %s", got)
		}
	}
	for _, target := range []string{"https://192.0.2.1/welcome", "https://public.example.test/welcome", "https://example.0xtech"} {
		if got := HomeDestination(HomeGroupRequest{Mode: "url", URL: &target}); got != target {
			t.Errorf("valid destination %q became %q", target, got)
		}
	}
}
