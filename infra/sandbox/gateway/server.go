package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"
)

type errorResponse struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

type cancelResponse struct {
	ExecutionID string `json:"execution_id"`
	Cancelled   bool   `json:"cancelled"`
}

func NewHTTPHandler(cfg Config, docker DockerClient, executor *SandboxExecutor) http.Handler {
	mux := http.NewServeMux()
	auth := func(next http.HandlerFunc) http.HandlerFunc {
		return requireAuth(cfg.AuthToken, next)
	}

	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		pingCtx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()

		body := map[string]any{
			"runtime_image":       cfg.RuntimeImage,
			"oci_runtime":         cfg.OCIRuntime,
			"require_oci_runtime": cfg.RequireOCIRuntime,
		}
		if err := docker.Ping(pingCtx); err != nil {
			body["status"] = "degraded"
			body["docker_ok"] = false
			body["error"] = "docker_unavailable"
			writeJSON(w, http.StatusServiceUnavailable, body)
			return
		}
		body["docker_ok"] = true
		if err := executor.CheckRuntime(pingCtx); err != nil {
			body["status"] = "degraded"
			body["runtime_ok"] = false
			body["error"] = "sandbox_runtime_unavailable"
			writeJSON(w, http.StatusServiceUnavailable, body)
			return
		}
		body["status"] = "ok"
		body["runtime_ok"] = true
		writeJSON(w, http.StatusOK, body)
	})

	mux.HandleFunc("GET /metrics", auth(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(executor.Metrics().RenderPrometheus()))
	}))

	mux.HandleFunc("POST /v1/execute", auth(func(w http.ResponseWriter, r *http.Request) {
		metrics := executor.Metrics()
		if r.ContentLength > cfg.MaxRequestBytes {
			writeExecuteError(w, metrics, http.StatusRequestEntityTooLarge, "invalid", "sandbox_request_too_large", "request body exceeds maximum allowed size")
			return
		}

		lease, admErr := executor.Admission().TryAcquire(r.ContentLength)
		if admErr != nil {
			writeExecuteError(w, metrics, http.StatusTooManyRequests, "busy", "sandbox_busy", "sandbox inflight admission budget exhausted")
			return
		}
		var releaseOnce sync.Once
		releaseLease := func() {
			releaseOnce.Do(lease.Release)
		}
		defer releaseLease()

		r.Body = http.MaxBytesReader(w, lease.WrapBody(r.Body), cfg.MaxRequestBytes)
		var req ExecuteRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			var maxBytesErr *http.MaxBytesError
			switch {
			case errors.Is(err, ErrBusy):
				writeExecuteError(w, metrics, http.StatusTooManyRequests, "busy", "sandbox_busy", "sandbox inflight admission budget exhausted")
			case errors.As(err, &maxBytesErr):
				writeExecuteError(w, metrics, http.StatusRequestEntityTooLarge, "invalid", "sandbox_request_too_large", "request body exceeds maximum allowed size")
			default:
				writeExecuteError(w, metrics, http.StatusBadRequest, "invalid", "sandbox_request_invalid", "invalid JSON payload")
			}
			return
		}

		idempotencyKey := resolveIdempotencyKey(
			r.Header.Get("X-Idempotency-Key"),
			req.IdempotencyKey,
		)
		if idempotencyKey != "" && !isValidIdempotencyKey(idempotencyKey) {
			log.Printf(
				"sandbox_idempotency_key_invalid execution_id=%s key_hash=%s",
				req.ExecutionID,
				idempotencyKeyHash(idempotencyKey),
			)
			writeExecuteError(
				w,
				metrics,
				http.StatusBadRequest,
				"invalid",
				"sandbox_idempotency_key_invalid",
				"idempotency key must be 1-256 printable ASCII characters",
			)
			return
		}
		if idempotencyKey != "" {
			executeIdempotent(w, r, metrics, executor, &req, idempotencyKey, releaseLease)
			return
		}

		resp, err := executor.Execute(r.Context(), &req)
		if err != nil {
			handleExecuteError(w, metrics, err)
			return
		}

		metrics.IncOutcome(resp.outcomeLabel())
		writeJSON(w, http.StatusOK, resp)
	}))

	mux.HandleFunc("POST /v1/executions/{execution_id}/cancel", auth(func(w http.ResponseWriter, r *http.Request) {
		execID := strings.TrimSpace(r.PathValue("execution_id"))
		cancelled, err := executor.Cancel(r.Context(), execID)
		if err != nil {
			if errors.Is(err, ErrInvalidRequest) {
				writeJSON(w, http.StatusBadRequest, errorResponse{
					Error:   "sandbox_request_invalid",
					Message: err.Error(),
				})
				return
			}
			log.Printf("sandbox_cancel_error execution_id=%s err=%v", execID, err)
			writeJSON(w, http.StatusInternalServerError, errorResponse{
				Error:   "sandbox_internal_error",
				Message: "failed to cancel sandbox execution",
			})
			return
		}
		writeJSON(w, http.StatusOK, cancelResponse{
			ExecutionID: execID,
			Cancelled:   cancelled,
		})
	}))

	return mux
}

func executeIdempotent(
	w http.ResponseWriter,
	r *http.Request,
	metrics *GatewayMetrics,
	executor *SandboxExecutor,
	req *ExecuteRequest,
	key string,
	releaseLease func(),
) {
	store := executor.Idempotency()
	fingerprint := executeRequestFingerprint(*req)
	keyHash := idempotencyKeyHash(key)
	for {
		reservation := store.Begin(key, fingerprint)
		switch reservation.State {
		case idempotencyReplayed:
			metrics.IncOutcome("replay")
			w.Header().Set("X-Idempotency-Replay", "true")
			writeJSON(w, http.StatusOK, reservation.Response)
			return
		case idempotencyConflict:
			log.Printf(
				"sandbox_idempotency_conflict execution_id=%s key_hash=%s",
				req.ExecutionID,
				keyHash,
			)
			writeExecuteError(
				w,
				metrics,
				http.StatusConflict,
				"conflict",
				"sandbox_idempotency_conflict",
				"idempotency key was already used with a different request payload",
			)
			return
		case idempotencyWaiting:
			// Release request admission lease while waiting so concurrent retries do not exhaust gateway capacity.
			releaseLease()
			select {
			case <-reservation.Wait:
				continue
			case <-r.Context().Done():
				writeExecuteError(
					w,
					metrics,
					http.StatusRequestTimeout,
					"cancelled",
					"sandbox_cancelled",
					"sandbox execution cancelled",
				)
				return
			}
		case idempotencyOwned:
			resp, err := executor.Execute(r.Context(), req)
			if err != nil {
				store.Abort(reservation.Token, key)
				handleExecuteError(w, metrics, err)
				return
			}
			if resp.TerminationReason == "staging_failed" {
				store.Abort(reservation.Token, key)
			} else {
				store.Complete(reservation.Token, key, fingerprint, resp)
			}
			metrics.IncOutcome(resp.outcomeLabel())
			writeJSON(w, http.StatusOK, resp)
			return
		}
	}
}

func requireAuth(expectedToken string, next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token := strings.TrimSpace(r.Header.Get("X-Sandbox-Token"))
		if subtle.ConstantTimeCompare([]byte(token), []byte(expectedToken)) != 1 {
			writeJSON(w, http.StatusUnauthorized, errorResponse{
				Error:   "sandbox_auth_failed",
				Message: "invalid sandbox auth token",
			})
			return
		}
		next(w, r)
	}
}

func writeExecuteError(w http.ResponseWriter, metrics *GatewayMetrics, status int, outcome, code, msg string) {
	metrics.IncOutcome(outcome)
	if status == http.StatusTooManyRequests {
		w.Header().Set("Retry-After", "1")
	}
	writeJSON(w, status, errorResponse{Error: code, Message: msg})
}

func handleExecuteError(w http.ResponseWriter, metrics *GatewayMetrics, err error) {
	switch {
	case errors.Is(err, ErrInvalidRequest):
		writeExecuteError(w, metrics, http.StatusBadRequest, "invalid", "sandbox_request_invalid", err.Error())
	case errors.Is(err, ErrCancelled):
		writeExecuteError(w, metrics, http.StatusRequestTimeout, "cancelled", "sandbox_cancelled", "sandbox execution cancelled")
	case errors.Is(err, ErrBusy):
		writeExecuteError(w, metrics, http.StatusTooManyRequests, "busy", "sandbox_busy", "sandbox concurrency capacity exhausted")
	case errors.Is(err, ErrRuntimeUnavailable):
		log.Printf("sandbox_runtime_unavailable err=%v", err)
		writeExecuteError(w, metrics, http.StatusServiceUnavailable, "runtime_unavailable", "sandbox_runtime_unavailable", "required sandbox OCI runtime unavailable")
	case errors.Is(err, ErrDockerUnavailable):
		log.Printf("sandbox_docker_unavailable err=%v", err)
		writeExecuteError(w, metrics, http.StatusServiceUnavailable, "error", "sandbox_unavailable", "sandbox runtime daemon unavailable")
	default:
		log.Printf("sandbox_execution_internal_error err=%v", err)
		writeExecuteError(w, metrics, http.StatusInternalServerError, "error", "sandbox_internal_error", "sandbox execution failed")
	}
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}
