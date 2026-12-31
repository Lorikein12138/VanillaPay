package platform

import (
	"encoding/json"
	"errors"
	"net/http"

	"github.com/go-chi/chi/v5/middleware"
)

// WriteResult writes the API envelope with the request ID assigned by chi.
func WriteResult(w http.ResponseWriter, r *http.Request, data any, err error, successStatus int) {
	WriteResultWithDetails(w, middleware.GetReqID(r.Context()), data, err, successStatus, nil)
}

// WriteResultWithDetails allows handlers to supply a request ID and public error details.
func WriteResultWithDetails(w http.ResponseWriter, requestID string, data any, err error, successStatus int, details map[string]any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if err == nil {
		w.WriteHeader(successStatus)
		_ = json.NewEncoder(w).Encode(map[string]any{"data": data, "error": nil, "request_id": requestID})
		return
	}

	status := http.StatusInternalServerError
	code := "INTERNAL_ERROR"
	fields := map[string]string{}
	var api *Error
	if errors.As(err, &api) {
		code = api.Code
		if api.HTTPStatus > 0 {
			status = api.HTTPStatus
		}
		if api.Fields != nil {
			fields = api.Fields
		}
	}
	if details == nil {
		details = map[string]any{}
	}
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"error":      map[string]any{"code": code, "message": code, "fields": fields, "details": details},
		"request_id": requestID,
	})
}
