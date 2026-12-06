package config

import (
	"context"
	"math"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestPropertiesAndEnv(t *testing.T) {
	t.Setenv("ATHENA_HTTP_ADDR", "")
	t.Setenv("PORT", "9090")
	t.Setenv("ATHENA_ENV", "production")
	t.Setenv("ATHENA_DATABASE_POOL_SIZE", "bad")
	t.Setenv("ATHENA_COOKIE_SECURE", "notbool")
	t.Setenv("ATHENA_SANDBOX_MAX_INPUT_TOTAL_BYTES", "notint64")
	t.Setenv("ATHENA_EMBEDDING_TIMEOUT_SECONDS", "notfloat")
	t.Setenv("ATHENA_RERANK_MIN_SCORE", "null")

	props := LoadFromEnv()
	if !props.IsProduction() {
		t.Fatalf("expected production")
	}
	if props.HTTPAddr != "0.0.0.0:9090" {
		t.Fatalf("expected PORT fallback, got %q", props.HTTPAddr)
	}
	if props.DatabasePoolSize != 20 || props.CookieSecure || props.Rerank.MinScore != nil {
		t.Fatalf("unexpected fallback values: %+v", props)
	}

	t.Setenv("ATHENA_DATABASE_POOL_SIZE", "33")
	t.Setenv("ATHENA_COOKIE_SECURE", "true")
	t.Setenv("ATHENA_SANDBOX_MAX_INPUT_TOTAL_BYTES", "12345")
	t.Setenv("ATHENA_EMBEDDING_TIMEOUT_SECONDS", "12.5")
	t.Setenv("ATHENA_RERANK_MIN_SCORE", "0.55")
	props2 := LoadFromEnv()
	if props2.DatabasePoolSize != 33 || !props2.CookieSecure || props2.Sandbox.MaxInputTotalBytes != 12345 ||
		props2.Embedding.TimeoutSeconds != 12.5 || props2.Rerank.MinScore == nil || *props2.Rerank.MinScore != 0.55 {
		t.Fatalf("unexpected parsed env values: %+v", props2)
	}

	if got := (RunWorkerProperties{CancelPollSeconds: 0}).ResolveCancelPollInterval(); got != time.Second {
		t.Fatalf("got %v, want 1s", got)
	}
	if got := (RunWorkerProperties{CancelPollSeconds: math.NaN()}).ResolveCancelPollInterval(); got != time.Second {
		t.Fatalf("got %v, want 1s", got)
	}
	if got := (RunWorkerProperties{CancelPollSeconds: math.Inf(1)}).ResolveCancelPollInterval(); got != time.Second {
		t.Fatalf("got %v, want 1s", got)
	}
	if got := (RunWorkerProperties{CancelPollSeconds: 0.01}).ResolveCancelPollInterval(); got != 50*time.Millisecond {
		t.Fatalf("got %v, want 50ms", got)
	}
	if got := (RunWorkerProperties{CancelPollSeconds: 0.25}).ResolveCancelPollInterval(); got != 250*time.Millisecond {
		t.Fatalf("got %v, want 250ms", got)
	}
}

func TestValidateGuardrails(t *testing.T) {
	if err := ValidateGuardrails(nil); err != nil {
		t.Fatalf("nil props should pass")
	}
	if err := ValidateGuardrails(&AthenaProperties{Env: "development", Guardrails: GuardrailsProperties{Enabled: true}}); err != nil {
		t.Fatalf("dev should pass")
	}
	base := func() *AthenaProperties {
		return &AthenaProperties{
			Env:          "production",
			CookieSecure: true,
			Guardrails:   GuardrailsProperties{Enabled: true},
			Redis:        RedisProperties{URL: "redis://localhost:6379/0"},
			Feishu:       FeishuProperties{Enabled: true, AppID: "a", AppSecret: "b", RedirectURI: "https://x/cb"},
			Sandbox:      SandboxProperties{Mode: "remote", Endpoint: "https://sb", AuthToken: "tok"},
		}
	}
	if err := ValidateGuardrails(base()); err != nil {
		t.Fatalf("valid prod config should pass, got %v", err)
	}
	p := base()
	p.AuthMockEnabled = true
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected auth_mock error")
	}
	p = base()
	p.Redis.URL = ""
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected redis error")
	}
	p = base()
	p.Feishu.AppSecret = ""
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected feishu incomplete error")
	}
	p = base()
	p.CookieSecure = false
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected cookie_secure error")
	}
	p = base()
	p.Sandbox.Mode = "local"
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected sandbox mode error")
	}
	p = base()
	p.Sandbox.AuthToken = ""
	if err := ValidateGuardrails(p); err == nil {
		t.Fatalf("expected sandbox incomplete error")
	}
}

func TestHTTPTimeJSON(t *testing.T) {
	c1 := NewDefaultHTTPClient(0)
	if c1.Timeout != 30*time.Second {
		t.Fatalf("expected 30s default timeout")
	}
	c2 := NewDefaultHTTPClient(5 * time.Second)
	if c2.Timeout != 5*time.Second {
		t.Fatalf("expected 5s timeout")
	}
	c3 := NewStreamingHTTPClient()
	if c3.Timeout != 0 {
		t.Fatalf("expected 0 streaming timeout")
	}
	tr, ok := c3.Transport.(*http.Transport)
	if !ok || tr == nil || tr.DialContext == nil || tr.TLSHandshakeTimeout != 10*time.Second || tr.ExpectContinueTimeout != time.Second {
		t.Fatalf("unexpected streaming transport timeouts: %+v", tr)
	}
	now := NowUTC()
	if now.Location() != time.UTC {
		t.Fatalf("expected UTC")
	}
	if FormatISOPtr(nil) != nil {
		t.Fatalf("expected nil for nil time")
	}
	if s := FormatISOPtr(&now); s == nil || !strings.HasSuffix(*s, "Z") {
		t.Fatalf("unexpected ISO string: %v", s)
	}
	b, err := MarshalCompactJSON(map[string]int{"a": 1})
	if err != nil || string(b) != `{"a":1}` {
		t.Fatalf("MarshalCompactJSON = %s, %v", string(b), err)
	}
}

func TestDatabaseAndRedisHelpers(t *testing.T) {
	var nilBundle *DBBundle
	if err := nilBundle.Close(); err != nil {
		t.Fatalf("nil bundle Close should return nil")
	}
	if _, err := OpenDatabase(context.Background(), "  "); err == nil {
		t.Fatalf("expected error on empty dsn")
	}
	if _, err := OpenDatabase(context.Background(), "postgres://127.0.0.1:1/nonexistent?connect_timeout=1"); err == nil {
		t.Fatalf("expected connection error")
	}
	if err := RunMigrations("  "); err == nil {
		t.Fatalf("expected error on empty dsn for migrations")
	}
	if err := RunMigrations("invalid://dsn"); err == nil {
		t.Fatalf("expected error on invalid dsn for migrations")
	}
	rc, err := NewRedisClient(context.Background(), "  ")
	if err != nil || rc != nil {
		t.Fatalf("expected nil redis client on empty URL, got %v %v", rc, err)
	}
	if _, err := NewRedisClient(context.Background(), "://bad-url"); err == nil {
		t.Fatalf("expected parse error for bad redis url")
	}
	if _, err := NewRedisClient(context.Background(), "redis://127.0.0.1:1/0"); err == nil {
		t.Fatalf("expected ping error for unreachable redis")
	}
}
