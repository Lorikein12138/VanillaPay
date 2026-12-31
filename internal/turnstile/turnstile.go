package turnstile

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"vanillapay/internal/platform"
)

type Verifier interface {
	Verify(context.Context, string, string, string, string) (bool, error)
}

type Siteverify struct {
	Client *http.Client
}

func (v Siteverify) Verify(ctx context.Context, secret, token, action, hostname string) (bool, error) {
	if secret == "" || token == "" {
		return false, nil
	}
	client := v.Client
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	}
	form := url.Values{"secret": {secret}, "response": {token}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://challenges.cloudflare.com/turnstile/v0/siteverify", strings.NewReader(form.Encode()))
	if err != nil {
		return false, errors.New("turnstile request could not be created")
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	response, err := client.Do(req)
	if err != nil {
		return false, errors.New("turnstile verification unavailable")
	}
	defer func() { _ = response.Body.Close() }() // Cleanup must not replace the operation result.
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return false, errors.New("turnstile verification unavailable")
	}
	var result struct {
		Success  bool   `json:"success"`
		Action   string `json:"action"`
		Hostname string `json:"hostname"`
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 16<<10)).Decode(&result); err != nil {
		return false, errors.New("turnstile response invalid")
	}
	return result.Success && result.Action == action && strings.EqualFold(result.Hostname, hostname), nil
}

func Verify(ctx context.Context, verifier Verifier, secret, token, action, hostname string) error {
	if token == "" {
		return &platform.Error{Code: "TURNSTILE_FAILED", HTTPStatus: http.StatusBadRequest}
	}
	valid, err := verifier.Verify(ctx, secret, token, action, hostname)
	if err != nil {
		return &platform.Error{Code: "TURNSTILE_UNAVAILABLE", HTTPStatus: http.StatusServiceUnavailable}
	}
	if !valid {
		return &platform.Error{Code: "TURNSTILE_FAILED", HTTPStatus: http.StatusBadRequest}
	}
	return nil
}
