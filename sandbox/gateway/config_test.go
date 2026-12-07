package main

import (
	"os"
	"path/filepath"
	"testing"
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
