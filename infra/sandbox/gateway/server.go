package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strings"
	"time"
)

type errorResponse struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

func NewHTTPHandler(cfg Config, docker DockerClient, executor *SandboxExecutor) http.Handler {
	mux := http.NewServeMux()

	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		pingCtx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := docker.Ping(pingCtx); err != nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"status":        "degraded",
				"docker_ok":     false,
				"runtime_image": cfg.RuntimeImage,
				"error":         "docker_unavailable",
			})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"status":        "ok",
			"docker_ok":     true,
			"runtime_image": cfg.RuntimeImage,
		})
	})

	mux.HandleFunc("POST /v1/execute", func(w http.ResponseWriter, r *http.Request) {
		token := strings.TrimSpace(r.Header.Get("X-Sandbox-Token"))
		if subtle.ConstantTimeCompare([]byte(token), []byte(cfg.AuthToken)) != 1 {
			writeJSON(w, http.StatusUnauthorized, errorResponse{
				Error:   "sandbox_auth_failed",
				Message: "invalid sandbox auth token",
			})
			return
		}

		r.Body = http.MaxBytesReader(w, r.Body, cfg.MaxRequestBytes)
		var req ExecuteRequest
		dec := json.NewDecoder(r.Body)
		if err := dec.Decode(&req); err != nil {
			var maxBytesErr *http.MaxBytesError
			if errors.As(err, &maxBytesErr) {
				writeJSON(w, http.StatusRequestEntityTooLarge, errorResponse{
					Error:   "sandbox_request_too_large",
					Message: "request body exceeds maximum allowed size",
				})
				return
			}
			writeJSON(w, http.StatusBadRequest, errorResponse{
				Error:   "sandbox_request_invalid",
				Message: "invalid JSON payload",
			})
			return
		}

		resp, err := executor.Execute(r.Context(), req)
		if err != nil {
			switch {
			case errors.Is(err, ErrInvalidRequest):
				writeJSON(w, http.StatusBadRequest, errorResponse{
					Error:   "sandbox_request_invalid",
					Message: err.Error(),
				})
			case errors.Is(err, ErrBusy):
				writeJSON(w, http.StatusTooManyRequests, errorResponse{
					Error:   "sandbox_busy",
					Message: "sandbox concurrency capacity exhausted",
				})
			case errors.Is(err, ErrDockerUnavailable):
				log.Printf("sandbox_docker_unavailable err=%v", err)
				writeJSON(w, http.StatusServiceUnavailable, errorResponse{
					Error:   "sandbox_unavailable",
					Message: "sandbox runtime daemon unavailable",
				})
			default:
				log.Printf("sandbox_execution_internal_error err=%v", err)
				writeJSON(w, http.StatusInternalServerError, errorResponse{
					Error:   "sandbox_internal_error",
					Message: "sandbox execution failed",
				})
			}
			return
		}

		writeJSON(w, http.StatusOK, resp)
	})

	return mux
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}
