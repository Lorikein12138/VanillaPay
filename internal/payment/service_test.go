package payment

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"vanillapay/internal/portal"
)

func TestUnit_OrderReadsUsePortalAuthorization(t *testing.T) {
	h := Handler{Orders: &portal.Service{}}
	for name, handle := range map[string]http.HandlerFunc{
		"list": h.ListOrders, "detail": h.OrderDetail, "export": h.ExportOrders,
	} {
		t.Run(name, func(t *testing.T) {
			r := httptest.NewRequest(http.MethodGet, "/", nil)
			r.Header.Set("Sec-Fetch-Site", "same-origin")
			w := httptest.NewRecorder()
			handle(w, r)
			var body struct {
				Error struct{ Code string }
			}
			if w.Code != http.StatusUnauthorized || json.Unmarshal(w.Body.Bytes(), &body) != nil || body.Error.Code != "UNAUTHENTICATED" {
				t.Fatalf("expected unauthenticated JSON response, got %d %s", w.Code, w.Body)
			}
		})
	}
}

func TestUnit_ExactCentsAndFloatAllocation(t *testing.T) {
	got, err := ParseCents("12.30")
	if err != nil || got != 1230 || FormatMoney(got) != "12.30" {
		t.Fatalf("exact cents parse/format = %d, %q, %v", got, FormatMoney(got), err)
	}
	allocated, err := AllocateAmount(100, "down", 2, 1, 999, map[int64]struct{}{100: {}, 99: {}})
	if err != nil || allocated != 98 {
		t.Fatalf("float allocation = %d, %v; want 98", allocated, err)
	}
	if _, err := AllocateAmount(100, "down", 2, 1, 999, map[int64]struct{}{100: {}, 99: {}, 98: {}}); err == nil || err.Error() != "AMOUNT_CAPACITY_EXHAUSTED" {
		t.Fatalf("exhausted float allocation error = %v", err)
	}
}

func TestUnit_CanonicalPaymentSignatureParameters(t *testing.T) {
	params := url.Values{"z": {"last"}, "a": {"first"}, "empty": {""}, "sign": {"ignored"}, "sign_type": {"ignored"}}
	got, err := Canonical(params)
	if err != nil || got != "a=first&z=last" {
		t.Fatalf("Canonical() = %q, %v", got, err)
	}
	params.Add("a", "duplicate")
	if _, err := Canonical(params); err == nil {
		t.Fatal("repeated signature field was accepted")
	}
}

func TestUnit_ProtocolFormRejectsDuplicatesMixedSourcesAndInvalidUTF8(t *testing.T) {
	for _, tc := range []struct {
		name string
		url  string
		body string
	}{
		{name: "duplicate-query", url: "/submit?pid=1&pid=2"},
		{name: "duplicate-body", url: "/submit", body: "pid=1&pid=2"},
		{name: "query-and-body-differ", url: "/submit?pid=1", body: "pid=2"},
		{name: "invalid-utf8", url: "/submit", body: "name=%FF"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodPost, tc.url, strings.NewReader(tc.body))
			req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			if values, err := parseProtocolParams(req); err == nil {
				t.Errorf("parseProtocolParams() = %#v, want error", values)
			}
		})
	}
}

// Only POST /api.php tolerates an echoed parameter; every other protocol
// entry keeps rejecting a key in both the query and the form.
func TestUnit_ProtocolFormRejectsEchoOutsideV1Actions(t *testing.T) {
	req := httptest.NewRequest(http.MethodPost, "/api/pay/query?sign=s", strings.NewReader("pid=1&sign=s"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	if values, err := parseProtocolParams(req); err == nil {
		t.Fatalf("parseProtocolParams() = %#v, want error for echoed sign", values)
	}
	req = httptest.NewRequest(http.MethodPost, "/api.php?out_trade_no=a", strings.NewReader("out_trade_no=b"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	if values, err := parseV1ActionParams(req); err == nil {
		t.Fatalf("parseV1ActionParams() = %#v, want error for differing values", values)
	}
}

// sub2api's act=order query sends every parameter in both the query and the
// form; identical values must be accepted as one parameter.
func TestUnit_ProtocolFormAcceptsIdenticalQueryAndBody(t *testing.T) {
	req := httptest.NewRequest(http.MethodPost, "/api.php?act=order&pid=1001&key=k&out_trade_no=o1", strings.NewReader("act=order&pid=1001&key=k&out_trade_no=o1&extra=x"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	values, err := parseV1ActionParams(req)
	if err != nil {
		t.Fatalf("parseV1ActionParams() error = %v", err)
	}
	for k, want := range map[string]string{"act": "order", "pid": "1001", "key": "k", "out_trade_no": "o1", "extra": "x"} {
		if got := values[k]; len(got) != 1 || got[0] != want {
			t.Errorf("%s = %#v, want [%q]", k, got, want)
		}
	}
}

func TestUnit_ReturnURLAcceptsReservedPaymentFields(t *testing.T) {
	for _, raw := range []string{
		"javascript:alert(1)",
		"https://user:pass@merchant.example/return",
		"https://merchant.example/return?route=one&route=two",
		"https://merchant.example/return?route=one;two",
	} {
		if validReturnURL(raw) {
			t.Errorf("validReturnURL(%q) unexpectedly accepted", raw)
		}
	}
	if !validReturnURL("https://merchant.example/return?campaign=spring&trade_no=old&%74rade_no=older&sign=old") {
		t.Fatal("ordinary HTTPS return URL was rejected")
	}
}
