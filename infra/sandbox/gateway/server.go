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
				"oci_runtime":   cfg.OCIRuntime,
				"error":         "docker_unavailable",
			})
			return
		}
		if err := executor.CheckRuntime(pingCtx); err != nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"status":              "degraded",
				"docker_ok":           true,
				"runtime_ok":          false,
				"runtime_image":       cfg.RuntimeImage,
				"oci_runtime":         cfg.OCIRuntime,
				"require_oci_runtime": cfg.RequireOCIRuntime,
				"error":               "sandbox_runtime_unavailable",
			})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"status":              "ok",
			"docker_ok":           true,
			"runtime_ok":          true,
			"runtime_image":       cfg.RuntimeImage,
			"oci_runtime":         cfg.OCIRuntime,
			"require_oci_runtime": cfg.RequireOCIRuntime,
		})
	})

	mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, r *http.Request) {
		token := strings.TrimSpace(r.Header.Get("X-Sandbox-Token"))
		if subtle.ConstantTimeCompare([]byte(token), []byte(cfg.AuthToken)) != 1 {
			writeJSON(w, http.StatusUnauthorized, errorResponse{
				Error:   "sandbox_auth_failed",
				Message: "invalid sandbox auth token",
			})
			return
		}
		w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(executor.Metrics().RenderPrometheus()))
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

		if r.ContentLength > cfg.MaxRequestBytes {
			executor.Metrics().IncOutcome("invalid")
			writeJSON(w, http.StatusRequestEntityTooLarge, errorResponse{
				Error:   "sandbox_request_too_large",
				Message: "request body exceeds maximum allowed size",
			})
			return
		}

		lease, admErr := executor.Admission().TryAcquire(r.ContentLength)
		if admErr != nil {
			executor.Metrics().IncOutcome("busy")
			w.Header().Set("Retry-After", "1")
			writeJSON(w, http.StatusTooManyRequests, errorResponse{
				Error:   "sandbox_busy",
				Message: "sandbox inflight admission budget exhausted",
			})
			return
		}
		defer lease.Release()

		r.Body = http.MaxBytesReader(w, lease.WrapBody(r.Body), cfg.MaxRequestBytes)
		var req ExecuteRequest
		dec := json.NewDecoder(r.Body)
		if err := dec.Decode(&req); err != nil {
			if errors.Is(err, ErrBusy) {
				executor.Metrics().IncOutcome("busy")
				w.Header().Set("Retry-After", "1")
				writeJSON(w, http.StatusTooManyRequests, errorResponse{
					Error:   "sandbox_busy",
					Message: "sandbox inflight admission budget exhausted",
				})
				return
			}
			executor.Metrics().IncOutcome("invalid")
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

		resp, err := executor.Execute(r.Context(), &req)
		if err != nil {
			switch {
			case errors.Is(err, ErrInvalidRequest):
				executor.Metrics().IncOutcome("invalid")
				writeJSON(w, http.StatusBadRequest, errorResponse{
					Error:   "sandbox_request_invalid",
					Message: err.Error(),
				})
			case errors.Is(err, ErrBusy):
				executor.Metrics().IncOutcome("busy")
				w.Header().Set("Retry-After", "1")
				writeJSON(w, http.StatusTooManyRequests, errorResponse{
					Error:   "sandbox_busy",
					Message: "sandbox concurrency capacity exhausted",
				})
			case errors.Is(err, ErrRuntimeUnavailable):
				executor.Metrics().IncOutcome("runtime_unavailable")
				log.Printf("sandbox_runtime_unavailable err=%v", err)
				writeJSON(w, http.StatusServiceUnavailable, errorResponse{
					Error:   "sandbox_runtime_unavailable",
					Message: "required sandbox OCI runtime unavailable",
				})
			case errors.Is(err, ErrDockerUnavailable):
				executor.Metrics().IncOutcome("error")
				log.Printf("sandbox_docker_unavailable err=%v", err)
				writeJSON(w, http.StatusServiceUnavailable, errorResponse{
					Error:   "sandbox_unavailable",
					Message: "sandbox runtime daemon unavailable",
				})
			default:
				executor.Metrics().IncOutcome("error")
				log.Printf("sandbox_execution_internal_error err=%v", err)
				writeJSON(w, http.StatusInternalServerError, errorResponse{
					Error:   "sandbox_internal_error",
					Message: "sandbox execution failed",
				})
			}
			return
		}

		switch {
		case resp.OOMKilled:
			executor.Metrics().IncOutcome("oom")
		case resp.TerminationReason == "staging_failed":
			executor.Metrics().IncOutcome("staging_failed")
		case resp.TimedOut:
			executor.Metrics().IncOutcome("timeout")
		default:
			executor.Metrics().IncOutcome("ok")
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
