package settings

import (
	"context"
	"encoding/json"
	"errors"
	"net/netip"
	"net/url"
	"path"
	"regexp"
	"strconv"
	"strings"
	"unicode"

	"github.com/jackc/pgx/v5"
	"golang.org/x/net/idna"
	"vanillapay/internal/platform"
)

type SEOSettings struct {
	Title           LanguageText `json:"title"`
	Description     LanguageText `json:"description"`
	CanonicalOrigin string       `json:"canonical_origin"`
	CoverAssetID    *string      `json:"cover_asset_id"`
}

type PublicSEO struct {
	Title           LanguageText `json:"title"`
	Description     LanguageText `json:"description"`
	CanonicalOrigin string       `json:"canonical_origin"`
	CoverURL        string       `json:"cover_url"`
}

type SEOContent struct {
	PublicSEO
	SiteName      string
	PublicBaseURL string
	Home          HomeGroupRequest
	Terms         LanguageText
	Privacy       LanguageText
}

var domainLabel = regexp.MustCompile(`^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$`)
var mediaAssetID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

func normalizeOrigin(raw string, allowHTTP bool) (string, bool) {
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" || u.User != nil || u.Opaque != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || strings.Contains(raw, "#") || (u.Path != "" && u.Path != "/") || (u.RawPath != "" && u.RawPath != "/") || strings.HasSuffix(u.Host, ":") {
		return "", false
	}
	if u.Scheme != "https" && !(allowHTTP && u.Scheme == "http") {
		return "", false
	}
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if addr, err := netip.ParseAddr(host); err == nil {
		if addr.Zone() != "" {
			return "", false
		}
		host = addr.String()
	} else {
		if strings.HasPrefix(u.Host, "[") {
			return "", false
		}
		host, err = idna.Lookup.ToASCII(host)
		if err != nil {
			return "", false
		}
		host = strings.TrimSuffix(strings.ToLower(host), ".")
		if len(host) > 253 {
			return "", false
		}
		labels := strings.Split(host, ".")
		last := labels[len(labels)-1]
		// Browsers parse numeric hostnames using IPv4 rules. Require the
		// conventional IP spelling above so origin comparisons stay stable.
		numeric := strings.Trim(last, "0123456789") == ""
		hexNumeric := strings.HasPrefix(last, "0x") && strings.Trim(last[2:], "0123456789abcdef") == ""
		if numeric || hexNumeric {
			return "", false
		}
		for _, label := range labels {
			if !domainLabel.MatchString(label) {
				return "", false
			}
		}
	}
	port := u.Port()
	if port != "" {
		number, err := strconv.Atoi(port)
		if err != nil || number < 1 || number > 65535 {
			return "", false
		}
		port = strconv.Itoa(number)
		if u.Scheme == "https" && port == "443" || u.Scheme == "http" && port == "80" {
			port = ""
		}
	}
	if u.Scheme == "http" {
		address, err := netip.ParseAddr(host)
		if host != "localhost" && (err != nil || !address.IsLoopback()) {
			return "", false
		}
	}
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	if port != "" {
		host += ":" + port
	}
	return u.Scheme + "://" + host, true
}

func validateSEOGroup(value json.RawMessage) (json.RawMessage, map[string]json.RawMessage, error) {
	var v SEOSettings
	if err := decodeGroup(value, &v); err != nil {
		return nil, nil, err
	}
	for _, p := range []*string{&v.Title.ZhCN, &v.Title.En, &v.Description.ZhCN, &v.Description.En} {
		*p = strings.TrimSpace(*p)
		if strings.ContainsFunc(*p, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\t' && r != '\r' }) {
			return nil, nil, errors.New("VALIDATION_ERROR")
		}
	}
	if textLength(v.Title.ZhCN) > 120 || textLength(v.Title.En) > 120 || textLength(v.Description.ZhCN) > 500 || textLength(v.Description.En) > 500 || len(v.CanonicalOrigin) > 2048 {
		return nil, nil, errors.New("VALIDATION_ERROR")
	}
	v.CanonicalOrigin = strings.TrimSpace(v.CanonicalOrigin)
	if v.CanonicalOrigin != "" {
		origin, ok := normalizeOrigin(v.CanonicalOrigin, false)
		if !ok {
			return nil, nil, errors.New("VALIDATION_ERROR")
		}
		v.CanonicalOrigin = origin
	}
	if v.CoverAssetID != nil && !mediaAssetID.MatchString(*v.CoverAssetID) {
		return nil, nil, errors.New("VALIDATION_ERROR")
	}
	return marshal(v), nil, nil
}

func validateSEOCover(ctx context.Context, tx pgx.Tx, clean json.RawMessage) error {
	var seo SEOSettings
	if err := json.Unmarshal(clean, &seo); err != nil {
		return err
	}
	if seo.CoverAssetID == nil {
		return nil
	}
	var exists bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM media_assets
		WHERE id=$1 AND kind='seo_cover' AND active AND owner_merchant_id IS NULL)`, *seo.CoverAssetID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return &platform.Error{Code: "VALIDATION_ERROR", HTTPStatus: 400}
	}
	return nil
}

const seoAssetJoins = `
	LEFT JOIN media_assets cover ON cover.id=s.seo->>'cover_asset_id' AND cover.kind='seo_cover' AND cover.active AND cover.owner_merchant_id IS NULL
	LEFT JOIN media_assets logo ON logo.id=s.site->>'logo_asset_id' AND logo.kind='logo' AND logo.active AND logo.owner_merchant_id IS NULL`

func effectiveSEO(site SiteGroupRequest, seo SEOSettings, coverID, base string, home HomeGroupRequest) PublicSEO {
	origin, ok := normalizeOrigin(seo.CanonicalOrigin, false)
	if !ok {
		origin, _ = normalizeOrigin(base, true)
	}
	for _, p := range []*string{&seo.Title.ZhCN, &seo.Title.En} {
		if strings.TrimSpace(*p) == "" {
			*p = site.SiteName
		}
	}
	if home.Mode != "html" && HomeDestination(home, origin, base) == "" {
		if seo.Description.ZhCN == "" {
			seo.Description.ZhCN = site.SiteName + " 是自托管的个人收款系统，支持易支付协议兼容、自动匹配收款通知和订单管理。"
		}
		if seo.Description.En == "" {
			seo.Description.En = site.SiteName + " is a self-hosted personal payment collection system with EPay protocol compatibility, automatic receipt matching and order management."
		}
	}
	coverURL := "/apple-touch-icon.png"
	if coverID != "" {
		coverURL = "/media/" + url.PathEscape(coverID)
	}
	return PublicSEO{Title: seo.Title, Description: seo.Description, CanonicalOrigin: origin, CoverURL: coverURL}
}

func (s *Service) GetSEOContent(ctx context.Context) (SEOContent, error) {
	var result SEOContent
	var site SiteGroupRequest
	var seo SEOSettings
	var coverID string
	err := s.pool.QueryRow(ctx, `SELECT site,jsonb_build_object('mode',home->'mode','url',home->'url'),seo,COALESCE(cover.id,logo.id,''),
		COALESCE((SELECT content FROM legal_versions WHERE kind='terms' ORDER BY revision DESC LIMIT 1),'{}'::jsonb),
		COALESCE((SELECT content FROM legal_versions WHERE kind='privacy' ORDER BY revision DESC LIMIT 1),'{}'::jsonb)
		FROM site_settings s`+seoAssetJoins+` WHERE s.singleton`).Scan(&site, &result.Home, &seo, &coverID, &result.Terms, &result.Privacy)
	if err != nil {
		return SEOContent{}, err
	}
	result.SiteName = site.SiteName
	result.PublicBaseURL = s.publicBaseURL
	result.PublicSEO = effectiveSEO(site, seo, coverID, s.publicBaseURL, result.Home)
	return result, nil
}

// HomeDestination returns the configured safe redirect or an empty string
// when the homepage must fall back to its default content.
func HomeDestination(home HomeGroupRequest, origins ...string) string {
	if home.Mode != "url" || home.URL == nil || !validPublicHTTPSURL(*home.URL) {
		return ""
	}
	u, err := url.Parse(*home.URL)
	if err != nil || strings.ContainsAny(*home.URL, "\\\r\n") {
		return ""
	}
	origin, ok := normalizeOrigin(u.Scheme+"://"+u.Host, false)
	if !ok {
		return ""
	}
	cleanPath := path.Clean("/" + strings.TrimPrefix(u.Path, "/"))
	if cleanPath == "/" || cleanPath == "/index.html" {
		for _, candidate := range origins {
			if normalized, ok := normalizeOrigin(candidate, true); ok {
				// A scheme-only redirect to the same homepage would loop after HTTPS.
				if strings.TrimPrefix(normalized, "http://") == strings.TrimPrefix(origin, "https://") || normalized == origin {
					return ""
				}
			}
		}
	}
	return u.String()
}
