package main

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestLoadConfigUnifiedMaxArtifactsTotalBytes(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "")
	t.Setenv("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "67108864")

	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("expected LoadConfig to succeed with shared env var, got %v", err)
	}
	if cfg.MaxArtifactsTotalByte != 67108864 {
		t.Fatalf("expected MaxArtifactsTotalByte=67108864, got %d", cfg.MaxArtifactsTotalByte)
	}
}

func TestLoadConfigRejectsMismatchedArtifactLimits(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "104857600")
	t.Setenv("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "52428800")

	if _, err := LoadConfig(); err == nil {
		t.Fatalf("expected LoadConfig to fail when SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES and ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES conflict")
	}
}

func TestLoadConfigAcceptsMatchingArtifactLimits(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "67108864")
	t.Setenv("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "67108864")

	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("expected LoadConfig to succeed when values match, got %v", err)
	}
	if cfg.MaxArtifactsTotalByte != 67108864 {
		t.Fatalf("expected MaxArtifactsTotalByte=67108864, got %d", cfg.MaxArtifactsTotalByte)
	}
}

func TestLoadConfigReadsAuthTokenFromFile(t *testing.T) {
	tokenPath := filepath.Join(t.TempDir(), "sandbox_auth_token")
	if err := os.WriteFile(tokenPath, []byte("file-secret-token\n"), 0o600); err != nil {
		t.Fatalf("failed to write token file: %v", err)
	}
	t.Setenv("SANDBOX_AUTH_TOKEN", "")
	t.Setenv("SANDBOX_AUTH_TOKEN_FILE", tokenPath)

	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("expected LoadConfig to succeed with SANDBOX_AUTH_TOKEN_FILE, got %v", err)
	}
	if cfg.AuthToken != "file-secret-token" {
		t.Fatalf("expected AuthToken=file-secret-token, got %q", cfg.AuthToken)
	}
}

func TestLoadConfigRequiresOCIRuntimeWhenEnforced(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_REQUIRE_OCI_RUNTIME", "true")
	t.Setenv("SANDBOX_OCI_RUNTIME", "")

	if _, err := LoadConfig(); err == nil {
		t.Fatalf("expected LoadConfig to fail when SANDBOX_REQUIRE_OCI_RUNTIME=true and SANDBOX_OCI_RUNTIME is empty")
	}

	t.Setenv("SANDBOX_OCI_RUNTIME", "runsc")
	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("expected LoadConfig to succeed with SANDBOX_OCI_RUNTIME=runsc, got %v", err)
	}
	if !cfg.RequireOCIRuntime || cfg.OCIRuntime != "runsc" {
		t.Fatalf("unexpected runtime config: %+v", cfg)
	}
}

func TestLoadConfigAdmissionAndLogBudgets(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_MAX_CONCURRENCY", "4")
	t.Setenv("SANDBOX_MAX_INFLIGHT_REQUESTS", "12")
	t.Setenv("SANDBOX_MAX_INFLIGHT_BYTES", "300000000")
	t.Setenv("SANDBOX_LOG_DRIVER", "local")
	t.Setenv("SANDBOX_LOG_MAX_SIZE", "5m")
	t.Setenv("SANDBOX_LOG_MAX_FILE", "3")
	t.Setenv("SANDBOX_MAX_LOG_STREAM_BYTES", "4194304")
	t.Setenv("SANDBOX_MAX_STAGING_BYTES", "67108864")

	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("LoadConfig failed: %v", err)
	}
	if cfg.MaxInflightRequests != 12 || cfg.MaxInflightBytes != 300000000 {
		t.Fatalf("unexpected admission config: req=%d bytes=%d", cfg.MaxInflightRequests, cfg.MaxInflightBytes)
	}
	if cfg.LogDriver != "local" || cfg.LogMaxSize != "5m" || cfg.LogMaxFile != "3" {
		t.Fatalf("unexpected log config: driver=%s size=%s file=%s", cfg.LogDriver, cfg.LogMaxSize, cfg.LogMaxFile)
	}
	if cfg.MaxLogStreamBytes != 4194304 || cfg.MaxStagingBytes != 67108864 {
		t.Fatalf("unexpected stream/staging limits: log=%d staging=%d", cfg.MaxLogStreamBytes, cfg.MaxStagingBytes)
	}
}

func TestLoadConfigIdempotencyStorage(t *testing.T) {
	t.Setenv("SANDBOX_AUTH_TOKEN", "test-token")
	t.Setenv("SANDBOX_IDEMPOTENCY_TTL_SECONDS", "120")
	t.Setenv("SANDBOX_IDEMPOTENCY_DIR", "/var/lib/sandbox-gateway/idempotency")
	t.Setenv("SANDBOX_IDEMPOTENCY_MAX_ENTRIES", "512")
	t.Setenv("SANDBOX_IDEMPOTENCY_MAX_BYTES", "1048576")

	cfg, err := LoadConfig()
	if err != nil {
		t.Fatalf("LoadConfig failed: %v", err)
	}
	if cfg.IdempotencyTTL != 120*time.Second {
		t.Fatalf("unexpected idempotency ttl: %s", cfg.IdempotencyTTL)
	}
	if cfg.IdempotencyStoreDir != "/var/lib/sandbox-gateway/idempotency" {
		t.Fatalf("unexpected idempotency dir: %q", cfg.IdempotencyStoreDir)
	}
	if cfg.IdempotencyMaxEntries != 512 || cfg.IdempotencyMaxBytes != 1048576 {
		t.Fatalf("unexpected idempotency bounds: entries=%d bytes=%d", cfg.IdempotencyMaxEntries, cfg.IdempotencyMaxBytes)
	}
}
