package settings

import (
	"bytes"
	"encoding/json"
	"encoding/xml"
	"image"
	"image/png"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"testing/fstest"

	"vanillapay/internal/auth"
	"vanillapay/internal/httpx"
	"vanillapay/internal/platform"
	"vanillapay/tests/backend/testsupport"
)

func TestHTTP_SEOSettingsAndIndex(t *testing.T) {
	db := testsupport.NewDatabase(t)
	fixture := testsupport.NewHTTPFixture(t, db)
	admin := bootstrapRecoveryAdmin(t, fixture, "seo-settings")
	initial := fixture.Request(t, http.MethodGet, "/api/v1/public/config", nil, "guest")
	if !strings.Contains(initial.Body.String(), "自托管") || !strings.Contains(initial.Body.String(), "self-hosted") || !strings.Contains(initial.Body.String(), "apple-touch-icon.png") {
		t.Fatalf("default public SEO is incomplete: %s", initial.Body.String())
	}
	value := map[string]any{"title": map[string]string{"zh_CN": "安全</script><script>alert(1)</script>", "en": "English title"}, "description": map[string]string{"zh_CN": "描述", "en": "English description"}, "canonical_origin": "https://canonical.example.test", "cover_asset_id": nil}
	version := recoverySettingsVersion(t, fixture)
	response := updateSettingsGroupHTTP(t, fixture, admin, "seo", value)
	assertRecoveryAPIError(t, response, http.StatusOK, "")
	value["canonical_origin"] = "https://example.4294967296"
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "seo", value), http.StatusBadRequest, "VALIDATION_ERROR")
	value["canonical_origin"] = "https://canonical.example.test"
	stale := fixture.Request(t, http.MethodPut, "/api/v1/console/settings/seo", map[string]any{"expected_version": version, "value": value}, admin)
	assertRecoveryAPIError(t, stale, http.StatusConflict, "VERSION_CONFLICT")
	guest := fixture.Request(t, http.MethodPut, "/api/v1/console/settings/seo", map[string]any{"expected_version": version, "value": value}, "guest")
	if guest.Code != 401 && guest.Code != 403 {
		t.Fatalf("guest update = %d", guest.Code)
	}

	shell, err := os.ReadFile("../../../web/index.html")
	if err != nil {
		t.Fatal(err)
	}
	router := httpx.NewRouterWithAssets(fixture.App, fstest.MapFS{"index.html": &fstest.MapFile{Data: shell}})
	raw := func(method, path string) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequest(method, "https://untrusted.example.test"+path, nil)
		res := httptest.NewRecorder()
		router.ServeHTTP(res, req)
		return res
	}
	if r := raw(http.MethodGet, "/?utm_source=tracking&lang=en"); r.Code != 200 || !strings.Contains(r.Body.String(), "https://canonical.example.test/?lang=en") || !strings.Contains(r.Body.String(), "English title") || strings.Contains(r.Body.String(), "untrusted.example.test") {
		t.Fatalf("English raw HTML status=%d body=%s", r.Code, r.Body.String())
	}
	if r := raw(http.MethodGet, "/index.html?lang=en"); r.Code != 301 || r.Header().Get("Location") != "/?lang=en" {
		t.Fatalf("duplicate home path = %d %s", r.Code, r.Header().Get("Location"))
	}
	if r := raw(http.MethodGet, "/?lang=und"); !strings.Contains(r.Body.String(), `<html lang="zh-CN"`) || strings.Contains(r.Body.String(), "?lang=und") {
		t.Fatalf("unknown language did not fall back to Chinese: %s", r.Body.String())
	}
	if r := raw(http.MethodGet, "/"); strings.Contains(r.Body.String(), "<script>alert(1)</script>") || !strings.Contains(r.Body.String(), "application/ld+json") {
		t.Fatalf("HTML or JSON-LD escaping failed: %s", r.Body.String())
	}
	for _, path := range []string{"/dashboard", "/orders/known-trade", "/console/merchants/42", "/pay/trade", "/console/seo", "/LOGIN", "/Console/SEO", "/ORDERS/TradeABC", "/CONSOLE/Merchants/MerchantABC", "/PAY/TradeABC"} {
		r := raw(http.MethodGet, path)
		if r.Code != 200 || r.Header().Get("X-Robots-Tag") != "noindex, nofollow" || r.Header().Get("Location") != "" || strings.Contains(r.Body.String(), "og:title") {
			t.Errorf("private %s status=%d, headers=%v", path, r.Code, r.Header())
		}
	}
	if r := raw(http.MethodGet, "/unknown-route"); r.Code != 404 || r.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("unknown returned %d / %s", r.Code, r.Header().Get("X-Robots-Tag"))
	}
	if r := raw(http.MethodHead, "/?lang=en"); r.Code != 200 || r.Body.Len() != 0 {
		t.Fatalf("HEAD status %d body=%d", r.Code, r.Body.Len())
	}
	if r := raw(http.MethodGet, "/sitemap.xml"); r.Code != 200 || !strings.Contains(r.Body.String(), "https://canonical.example.test/?lang=en") || strings.Contains(r.Body.String(), "/legal/") {
		t.Fatalf("sitemap %d %s", r.Code, r.Body.String())
	}
	if r := raw(http.MethodGet, "/sitemap.xml"); xml.Unmarshal(r.Body.Bytes(), new(struct {
		XMLName xml.Name `xml:"urlset"`
	})) != nil {
		t.Fatalf("malformed XML: %s", r.Body.String())
	}
	if r := raw(http.MethodGet, "/legal/terms"); r.Code != 404 || r.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("unpublished legal %d", r.Code)
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "footer_legal", map[string]any{"items": []any{}, "terms": map[string]string{"zh_CN": "条款 & <safe>", "en": ""}, "privacy": map[string]string{"zh_CN": "隐私", "en": "Privacy"}}), 200, "")
	if r := raw(http.MethodGet, "/LEGAL/privacy?lang=en&utm_source=tracking"); r.Code != 301 || r.Header().Get("Location") != "/legal/privacy?lang=en" {
		t.Fatalf("case variant of legal page: status=%d location=%q", r.Code, r.Header().Get("Location"))
	}
	if r := raw(http.MethodGet, "/legal/privacy?lang=en"); r.Code != 200 || !strings.Contains(r.Body.String(), "https://canonical.example.test/legal/privacy?lang=en") {
		t.Fatalf("canonical legal page: status=%d", r.Code)
	}
	if r := raw(http.MethodGet, "/LEGAL/PRIVACY?lang=en"); r.Code != 404 || r.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("invalid case of dynamic legal kind: status=%d", r.Code)
	}
	if r := raw(http.MethodGet, "/legal/terms?lang=en"); r.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("untranslated terms header = %s", r.Header().Get("X-Robots-Tag"))
	}
	if r := raw(http.MethodGet, "/sitemap.xml"); strings.Contains(r.Body.String(), "/legal/terms?lang=en") || !strings.Contains(r.Body.String(), "/legal/privacy?lang=en") {
		t.Fatalf("legal sitemap=%s", r.Body.String())
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "home", map[string]any{"mode": "html", "html": "<script>customContent()</script>", "url": nil}), 200, "")
	if r := raw(http.MethodGet, "/?lang=en"); strings.Contains(r.Body.String(), "customContent()") || strings.Contains(r.Body.String(), "hreflang") {
		t.Fatalf("custom HTML escaped sandbox = %s", r.Body.String())
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "home", map[string]any{"mode": "url", "html": nil, "url": "https://external.example.test/"}), 200, "")
	if r := raw(http.MethodGet, "/"); r.Code != 302 || r.Header().Get("Location") != "https://external.example.test/" {
		t.Fatalf("URL redirect=%d %s", r.Code, r.Header().Get("Location"))
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "home", map[string]any{"mode": "url", "html": nil, "url": "https://example.4294967296/"}), 200, "")
	if r := raw(http.MethodGet, "/"); r.Code != 200 || r.Header().Get("Location") != "" {
		t.Fatalf("invalid numeric-home redirect=%d %s", r.Code, r.Header().Get("Location"))
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "home", map[string]any{"mode": "url", "html": nil, "url": "https://canonical.example.test/index.html?lang=en"}), 200, "")
	if r := raw(http.MethodGet, "/"); r.Code != 200 {
		t.Fatalf("self redirect returned %d", r.Code)
	}
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "home", map[string]any{"mode": "url", "html": nil, "url": "https://pay.example.test/./index.html?lang=en"}), 200, "")
	if r := raw(http.MethodGet, "/"); r.Code != 200 {
		t.Fatalf("PublicBaseURL self redirect returned %d", r.Code)
	}
	var uploaded bytes.Buffer
	form := multipart.NewWriter(&uploaded)
	file, err := form.CreateFormFile("file", "cover.png")
	if err != nil {
		t.Fatal(err)
	}
	if err := png.Encode(file, image.NewNRGBA(image.Rect(0, 0, 600, 315))); err != nil {
		t.Fatal(err)
	}
	if err := form.Close(); err != nil {
		t.Fatal(err)
	}
	upload := fixture.RequestWithHeaders(t, http.MethodPost, "/api/v1/console/assets/seo-cover", bytes.NewReader(uploaded.Bytes()), admin, http.Header{"Content-Type": {form.FormDataContentType()}})
	var uploadedAsset struct {
		Data map[string]string `json:"data"`
	}
	if err := json.Unmarshal(upload.Body.Bytes(), &uploadedAsset); err != nil || upload.Code != 201 || uploadedAsset.Data["asset_id"] == "" {
		t.Fatalf("upload cover status %d %s", upload.Code, upload.Body.String())
	}
	value["cover_asset_id"] = uploadedAsset.Data["asset_id"]
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "seo", value), 200, "")
	coverURL := uploadedAsset.Data["url"]
	if r := raw(http.MethodGet, "/"); !strings.Contains(r.Body.String(), "https://canonical.example.test"+coverURL) {
		t.Fatalf("share cover missing from original HTML")
	}
	if r := raw(http.MethodGet, coverURL); r.Code != 200 || r.Header().Get("X-Robots-Tag") != "" {
		t.Fatalf("cover not publicly accessible: %d", r.Code)
	}

	merchantID, _ := db.SeedMerchant(t)
	qr, err := fixture.App.Services.Settings.UploadQR(t.Context(), platform.Actor{Role: "merchant", SubjectID: merchantID, MerchantID: merchantID}, "alipay", bytes.NewReader(qrPNG(t, "https://qr.alipay.com/seo-private")))
	if err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodGet, "https://pay.example.test/media/"+*qr.AssetID, nil)
	req.AddCookie(&http.Cookie{Name: "__Host-vp_merchant", Value: "expired-session"})
	rejectedMedia := httptest.NewRecorder()
	router.ServeHTTP(rejectedMedia, req)
	if rejectedMedia.Code != http.StatusUnauthorized || rejectedMedia.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("expired private-media session status=%d robots=%q", rejectedMedia.Code, rejectedMedia.Header().Get("X-Robots-Tag"))
	}
	hash, err := auth.HashPassword(fixturePassword, nil)
	if err != nil {
		t.Fatal(err)
	}
	var email string
	if err := db.Pool.QueryRow(t.Context(), `UPDATE merchants SET password_hash=$1 WHERE id=$2 RETURNING email_normalized`, hash, merchantID).Scan(&email); err != nil {
		t.Fatal(err)
	}
	const merchantClient = "merchant:seo-media"
	login := fixture.Request(t, http.MethodPost, "/api/v1/auth/login", auth.LoginRequest{Identifier: email, Password: fixturePassword}, merchantClient)
	assertRecoveryAPIError(t, login, http.StatusOK, "")
	var logoBytes bytes.Buffer
	if err := png.Encode(&logoBytes, image.NewNRGBA(image.Rect(0, 0, 64, 64))); err != nil {
		t.Fatal(err)
	}
	logo, err := fixture.App.Services.Settings.UploadLogo(t.Context(), platform.Actor{Role: "admin"}, &logoBytes)
	if err != nil {
		t.Fatal(err)
	}
	for _, publicURL := range []string{coverURL, logo["url"]} {
		media := fixture.Request(t, http.MethodGet, publicURL, nil, merchantClient)
		if media.Code != http.StatusOK || media.Header().Get("X-Robots-Tag") != "" {
			t.Fatalf("public asset authenticated GET status=%d robots=%q", media.Code, media.Header().Get("X-Robots-Tag"))
		}
	}
	privateMedia := fixture.Request(t, http.MethodGet, "/media/"+*qr.AssetID, nil, merchantClient)
	if privateMedia.Code != http.StatusOK || privateMedia.Header().Get("X-Robots-Tag") != "noindex, nofollow" {
		t.Fatalf("owner private-media status=%d robots=%q", privateMedia.Code, privateMedia.Header().Get("X-Robots-Tag"))
	}
	value["cover_asset_id"] = qr.AssetID
	assertRecoveryAPIError(t, updateSettingsGroupHTTP(t, fixture, admin, "seo", value), 400, "VALIDATION_ERROR")
	var snapshot map[string]json.RawMessage
	response = fixture.Request(t, http.MethodGet, "/api/v1/public/config", nil, "guest")
	if err := json.Unmarshal(response.Body.Bytes(), &snapshot); err != nil || strings.Contains(string(snapshot["data"]), *qr.AssetID) {
		t.Fatalf("private asset exposed in public config, err=%v", err)
	}
	if _, err := db.Pool.Exec(t.Context(), `UPDATE site_settings SET seo=jsonb_set(seo,'{canonical_origin}','"https://4294967296"'::jsonb)`); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"/", "/sitemap.xml"} {
		r := raw(http.MethodGet, path)
		if r.Code != http.StatusOK || !strings.Contains(r.Body.String(), "https://pay.example.test/") || strings.Contains(r.Body.String(), "https://4294967296") {
			t.Fatalf("stored invalid origin did not fall back on %s: status=%d", path, r.Code)
		}
	}
}

func TestDB_SEOSnapshotOmitsHomeHTML(t *testing.T) {
	db := testsupport.NewDatabase(t)
	application := db.NewApplication(t)
	if _, err := db.Pool.Exec(t.Context(), `UPDATE site_settings SET home='{"mode":"html","html":"<main>Large custom home content</main>","url":null}'::jsonb`); err != nil {
		t.Fatal(err)
	}
	content, err := application.Services.Settings.GetSEOContent(t.Context())
	if err != nil || content.Home.Mode != "html" || content.Home.HTML != nil {
		t.Fatalf("SEO snapshot should read only home mode and URL: %#v err=%v", content.Home, err)
	}
}
