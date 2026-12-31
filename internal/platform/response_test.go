package platform

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"testing"

	"github.com/go-chi/chi/v5/middleware"
)

func TestUnit_WriteResultEnvelope(t *testing.T) {
	for _, tc := range []struct {
		name   string
		err    error
		status int
		body   string
	}{
		{"created", nil, 201, `{"request_id":"context","data":{"ready":true},"error":null}`},
		{"wrapped", fmt.Errorf("save: %w", InvalidJSONField("email")), 400, `{"request_id":"context","error":{"code":"VALIDATION_ERROR","message":"VALIDATION_ERROR","fields":{"email":"invalid"},"details":{}}}`},
		{"missing status", &Error{Code: "FAILED"}, 500, `{"request_id":"context","error":{"code":"FAILED","message":"FAILED","fields":{},"details":{}}}`},
		{"internal", errors.New("private"), 500, `{"request_id":"context","error":{"code":"INTERNAL_ERROR","message":"INTERNAL_ERROR","fields":{},"details":{}}}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := context.WithValue(t.Context(), middleware.RequestIDKey, "context")
			r := httptest.NewRequestWithContext(ctx, http.MethodGet, "/", nil)
			r.Header.Set("X-Request-ID", "header")
			w := httptest.NewRecorder()
			WriteResult(w, r, map[string]bool{"ready": true}, tc.err, http.StatusCreated)
			checkResult(t, w, tc.status, tc.body)
		})
	}
}

func TestUnit_WriteResultWithDetails(t *testing.T) {
	w := httptest.NewRecorder()
	err := &Error{Code: "EMAIL_SEND_TOO_SOON", HTTPStatus: http.StatusTooManyRequests}
	WriteResultWithDetails(w, "explicit", nil, err, http.StatusOK, map[string]any{"retry_after_seconds": 42})
	checkResult(t, w, 429, `{"request_id":"explicit","error":{"code":"EMAIL_SEND_TOO_SOON","message":"EMAIL_SEND_TOO_SOON","fields":{},"details":{"retry_after_seconds":42}}}`)
}

func checkResult(t *testing.T, w *httptest.ResponseRecorder, status int, body string) {
	t.Helper()
	result := w.Result()
	defer func() { _ = result.Body.Close() }()
	if result.StatusCode != status || result.Header.Get("Content-Type") != "application/json; charset=utf-8" ||
		result.Header.Get("Cache-Control") != "no-store" || result.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("status=%d headers=%v, want %d and JSON response headers", result.StatusCode, result.Header, status)
	}
	var got, want map[string]any
	if json.Unmarshal(w.Body.Bytes(), &got) != nil || json.Unmarshal([]byte(body), &want) != nil || !reflect.DeepEqual(got, want) {
		t.Fatalf("response = %s, want %s", w.Body, body)
	}
}
