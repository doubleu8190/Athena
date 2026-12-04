package config_test

import (
	config "athena-golang/src/config"
	"testing"
)

func TestNormalizeDatabaseURL(t *testing.T) {
	got := config.NormalizeDatabaseURL("postgresql+asyncpg://postgres:pass@localhost:5432/athena")
	want := "postgresql://postgres:pass@localhost:5432/athena"
	if got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestProductionGuardrails(t *testing.T) {
	cfg, err := config.LoadFromEnv(config.MapEnvSource(map[string]string{
		"ATHENA_ENV":               "production",
		"ATHENA_AUTH_MOCK_ENABLED": "true",
		"ATHENA_REDIS_URL":         "redis://localhost:6379/0",
	}))
	if err != nil {
		t.Fatalf("unexpected load error: %v", err)
	}
	if err := cfg.ValidateProductionGuardrails(); err == nil {
		t.Fatal("expected production_mock_auth_forbidden error")
	}

	cfg2, err := config.LoadFromEnv(config.MapEnvSource(map[string]string{
		"ATHENA_ENV":       "production",
		"ATHENA_REDIS_URL": "",
	}))
	if err != nil {
		t.Fatalf("unexpected load error: %v", err)
	}
	if err := cfg2.ValidateProductionGuardrails(); err == nil {
		t.Fatal("expected production_redis_required error")
	}
}

func TestValidateStorageEndpointAndBucket(t *testing.T) {
	validEndpoints := []string{
		"minio:9000",
		"127.0.0.1:9000",
		"s3.amazonaws.com",
		"[::1]:9000",
	}
	for _, ep := range validEndpoints {
		if err := config.ValidateStorageEndpoint(ep); err != nil {
			t.Fatalf("expected valid endpoint %q, got %v", ep, err)
		}
	}
	invalidEndpoints := []string{
		"http://minio:9000",
		"minio:9000/path",
		"user:pass@minio:9000",
		"minio:99999",
	}
	for _, ep := range invalidEndpoints {
		if err := config.ValidateStorageEndpoint(ep); err == nil {
			t.Fatalf("expected invalid endpoint %q", ep)
		}
	}
	if !config.ValidStorageBucket("athena-bucket-01") {
		t.Fatal("expected valid bucket")
	}
	if config.ValidStorageBucket("athena..bucket") {
		t.Fatal("expected invalid bucket with double dot")
	}
}
