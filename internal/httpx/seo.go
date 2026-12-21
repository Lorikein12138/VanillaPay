package httpx

import (
	"context"
	"encoding/json"
	"encoding/xml"
	"errors"
	"html"
	"net/http"
	"strings"

	"vanillapay/internal/settings"
)

const noindex = "noindex, nofollow"

type seoHandler struct {
	load func(context.Context) (settings.SEOContent, error)
}

func (h seoHandler) content(ctx context.Context) (settings.SEOContent, error) {
	if h.load == nil {
		return settings.SEOContent{}, errors.New("SEO unavailable")
	}
	return h.load(ctx)
}

func restrictedRobots(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := strings.ToLower(r.URL.Path)
		for _, prefix := range []string{"/api", "/health", "/downloads"} {
			if p == prefix || strings.HasPrefix(p, prefix+"/") {
				w.Header().Set("X-Robots-Tag", noindex)
			}
		}
		if strings.HasSuffix(p, ".php") {
			w.Header().Set("X-Robots-Tag", noindex)
		}
		next.ServeHTTP(w, r)
	})
}

func requestLanguage(r *http.Request) string {
	if r.URL.Query().Get("lang") == "en" {
		return "en"
	}
	return "zh-CN"
}

func localized(value settings.LanguageText, lang string) string {
	if lang == "en" {
		return value.En
	}
	return value.ZhCN
}

func pageURL(origin, path, lang string) string {
	if lang == "en" {
		return origin + path + "?lang=en"
	}
	return origin + path
}

func canonicalPath(path string) string {
	path = strings.TrimRight(path, "/")
	if path == "" || path == "/index.html" {
		return "/"
	}
	// The router matches static segments without case sensitivity, while
	// the legal route validates the original dynamic kind.
	if section, kind, ok := strings.Cut(strings.TrimPrefix(path, "/"), "/"); ok && strings.EqualFold(section, "legal") && (kind == "terms" || kind == "privacy") {
		return "/legal/" + kind
	}
	return path
}

func knownPrivatePage(p string) bool {
	switch strings.ToLower(p) {
	case "/login", "/register", "/reset-password", "/dashboard", "/subscription", "/registration-review", "/orders", "/notifications", "/integration", "/devices", "/codes", "/banned", "/account", "/account/logs",
		"/console", "/console/setup", "/console/recovery", "/console/login", "/console/settings", "/console/seo", "/console/purchases", "/console/plans", "/console/orders", "/console/merchants", "/console/audit-logs", "/console/announcements", "/console/account":
		return true
	}
	if last := strings.LastIndex(p, "/"); last > 0 && last < len(p)-1 {
		switch strings.ToLower(p[:last]) {
		case "/orders", "/pay", "/console/orders", "/console/merchants":
			return true
		}
	}
	return false
}

func isPublicPage(p string) bool {
	return p == "/" || p == "/legal/terms" || p == "/legal/privacy"
}

func legalText(c settings.SEOContent, p string) settings.LanguageText {
	if p == "/legal/terms" {
		return c.Terms
	}
	return c.Privacy
}

func summary(text string) string {
	runes := []rune(strings.Join(strings.Fields(text), " "))
	if len(runes) > 180 {
		return string(runes[:179]) + "…"
	}
	return string(runes)
}

type pageMetadata struct {
	title, description, canonical, lang, siteName, image string
	bilingual, home, indexable                           bool
}

func metadata(c settings.SEOContent, p, lang string) pageMetadata {
	m := pageMetadata{title: "VanillaPay", lang: lang}
	if c.SiteName == "" {
		return m
	}
	m.siteName = c.SiteName
	m.title = c.SiteName
	if c.CanonicalOrigin == "" {
		return m
	}
	if p == "/" {
		m.home = true
		m.title = localized(c.Title, lang)
		m.description = localized(c.Description, lang)
		m.bilingual = c.Home.Mode != "html"
		canonicalLanguage := lang
		if !m.bilingual {
			canonicalLanguage = "zh-CN"
		}
		m.canonical = pageURL(c.CanonicalOrigin, p, canonicalLanguage)
		m.indexable = settings.HomeDestination(c.Home, c.CanonicalOrigin, c.PublicBaseURL) == ""
	} else {
		content := legalText(c, p)
		m.description = summary(localized(content, lang))
		m.indexable = m.description != ""
		m.bilingual = strings.TrimSpace(content.ZhCN) != "" && strings.TrimSpace(content.En) != ""
		label := "服务条款"
		if p == "/legal/privacy" {
			label = "隐私政策"
		}
		if lang == "en" {
			label = "Terms of Service"
			if p == "/legal/privacy" {
				label = "Privacy Policy"
			}
		}
		m.title = label + " · " + c.SiteName
		m.canonical = pageURL(c.CanonicalOrigin, p, lang)
	}
	m.image = c.CanonicalOrigin + c.CoverURL
	return m
}

func tag(builder *strings.Builder, attr, key, value string) {
	if value == "" {
		return
	}
	builder.WriteString(`<meta data-seo ` + attr + `="` + html.EscapeString(key) + `" content="` + html.EscapeString(value) + `">` + "\n")
}

func linkTag(builder *strings.Builder, rel, lang, target string) {
	builder.WriteString(`<link data-seo rel="` + rel + `" href="` + html.EscapeString(target) + `"`)
	if lang != "" {
		builder.WriteString(` hreflang="` + lang + `"`)
	}
	builder.WriteString(">\n")
}

func (m pageMetadata) markup(origin, p string) string {
	var b strings.Builder
	b.WriteString("<title data-seo>" + html.EscapeString(m.title) + "</title>\n")
	if !m.indexable {
		tag(&b, "name", "robots", noindex)
		return b.String()
	}
	tag(&b, "name", "robots", "index, follow")
	tag(&b, "name", "description", m.description)
	linkTag(&b, "canonical", "", m.canonical)
	if m.bilingual {
		linkTag(&b, "alternate", "zh-CN", pageURL(origin, p, "zh-CN"))
		linkTag(&b, "alternate", "en", pageURL(origin, p, "en"))
		linkTag(&b, "alternate", "x-default", pageURL(origin, p, "zh-CN"))
	}
	locale := "zh_CN"
	if m.lang == "en" {
		locale = "en_US"
	}
	for _, item := range [][2]string{{"og:type", "website"}, {"og:site_name", m.siteName}, {"og:title", m.title}, {"og:description", m.description}, {"og:url", m.canonical}, {"og:image", m.image}, {"og:locale", locale}} {
		tag(&b, "property", item[0], item[1])
	}
	if m.bilingual {
		alternate := "en_US"
		if m.lang == "en" {
			alternate = "zh_CN"
		}
		tag(&b, "property", "og:locale:alternate", alternate)
	}
	for _, item := range [][2]string{{"twitter:card", "summary_large_image"}, {"twitter:title", m.title}, {"twitter:description", m.description}, {"twitter:image", m.image}} {
		tag(&b, "name", item[0], item[1])
	}
	if m.home {
		schema := map[string]string{"@context": "https://schema.org", "@type": "WebSite", "name": m.siteName, "url": origin + "/"}
		if m.description != "" {
			schema["description"] = m.description
		}
		script, _ := json.Marshal(schema) // JSON escaping also protects the HTML script context.
		b.WriteString(`<script data-seo type="application/ld+json">` + string(script) + "</script>\n")
	}
	return b.String()
}

func (h seoHandler) index(w http.ResponseWriter, r *http.Request, body []byte) {
	p := canonicalPath(r.URL.Path)
	lang := requestLanguage(r)
	requestPath := strings.TrimRight(r.URL.Path, "/")
	if requestPath == "/index.html" || (p != "/" && isPublicPage(p) && p != requestPath) {
		http.Redirect(w, r, pageURL("", p, lang), http.StatusMovedPermanently)
		return
	}
	status := http.StatusOK
	m := pageMetadata{title: "VanillaPay"}
	var origin string
	if isPublicPage(p) {
		m.lang = lang
		content, err := h.content(r.Context())
		if err == nil {
			origin = content.CanonicalOrigin
			if p == "/" {
				if target := settings.HomeDestination(content.Home, origin, content.PublicBaseURL, "https://"+r.Host); target != "" {
					w.Header().Set("X-Robots-Tag", noindex)
					http.Redirect(w, r, target, http.StatusFound)
					return
				}
			} else {
				text := legalText(content, p)
				if strings.TrimSpace(text.ZhCN) == "" && strings.TrimSpace(text.En) == "" {
					status = http.StatusNotFound
				}
			}
			m = metadata(content, p, lang)
		} else {
			status = http.StatusServiceUnavailable
			w.Header().Set("Retry-After", "60")
		}
	} else if !knownPrivatePage(p) {
		status = http.StatusNotFound
	}
	if !m.indexable {
		w.Header().Set("X-Robots-Tag", noindex)
	}
	document := string(body)
	document = strings.Replace(document, "<title>VanillaPay</title>", m.markup(origin, p), 1)
	if m.lang != "" {
		document = strings.Replace(document, `<html lang="zh-CN">`, `<html lang="`+lang+`" data-seo-language="true">`, 1)
	}
	w.WriteHeader(status)
	if r.Method != http.MethodHead {
		_, _ = w.Write([]byte(document))
	}
}

func (h seoHandler) robots(w http.ResponseWriter, r *http.Request) {
	body := "User-agent: *\nDisallow: /api\nDisallow: /health\nDisallow: /downloads\nDisallow: /submit.php\nDisallow: /mapi.php\n"
	if content, err := h.content(r.Context()); err == nil && content.CanonicalOrigin != "" {
		body += "Sitemap: " + content.CanonicalOrigin + "/sitemap.xml\n"
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.Method != http.MethodHead {
		_, _ = w.Write([]byte(body))
	}
}

type sitemapEntry struct {
	Location string `xml:"loc"`
}
type sitemapDocument struct {
	XMLName xml.Name       `xml:"urlset"`
	NS      string         `xml:"xmlns,attr"`
	URLs    []sitemapEntry `xml:"url"`
}

func (h seoHandler) sitemap(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-cache")
	content, err := h.content(r.Context())
	if err != nil || content.CanonicalOrigin == "" {
		http.Error(w, http.StatusText(http.StatusServiceUnavailable), http.StatusServiceUnavailable)
		return
	}
	document := sitemapDocument{NS: "http://www.sitemaps.org/schemas/sitemap/0.9"}
	for _, p := range []string{"/", "/legal/terms", "/legal/privacy"} {
		for _, lang := range []string{"zh-CN", "en"} {
			m := metadata(content, p, lang)
			if m.indexable && (p != "/" || m.bilingual || lang == "zh-CN") {
				document.URLs = append(document.URLs, sitemapEntry{Location: m.canonical})
			}
		}
	}
	body, err := xml.Marshal(document)
	if err != nil {
		http.Error(w, http.StatusText(http.StatusInternalServerError), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/xml; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.Method != http.MethodHead {
		_, _ = w.Write(append([]byte(xml.Header), body...))
	}
}
