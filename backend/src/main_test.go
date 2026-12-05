package main

import (
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"testing"

	"athena-golang/src/config"
)

func TestBuildRouterAndHelpers(t *testing.T) {
	props := config.LoadFromEnv()
	props.Env = "test"
	props.MCP.SecretKey = base64.StdEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))
	props.MCP.SecretKeyVersion = 1

	cipher, err := initSecretCipher(props)
	if err != nil || cipher == nil {
		t.Fatalf("initSecretCipher failed: %v", err)
	}

	r := buildRouter(&config.DBBundle{}, nil, props)
	if r == nil {
		t.Fatal("buildRouter returned nil")
	}
	if len(r.Routes()) < 50 {
		t.Fatalf("expected >= 50 registered routes, got %d", len(r.Routes()))
	}

	// Health endpoint works without DB
	req := httptest.NewRequest(http.MethodGet, "/health", nil)
	w := httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusOK {
		t.Fatalf("GET /health = %d", w.Code)
	}

	// runAPI guardrail failure in production with mock auth enabled
	t.Setenv("ATHENA_ENV", "production")
	t.Setenv("ATHENA_AUTH_MOCK_ENABLED", "true")
	t.Setenv("ATHENA_GUARDRAILS_ENABLED", "true")
	if err := runAPI(); err == nil {
		t.Fatal("expected guardrail error in runAPI")
	}
	if err := runWorker(); err == nil {
		t.Fatal("expected guardrail error in runWorker")
	}
}
