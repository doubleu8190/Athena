package main

import (
	"errors"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds gateway runtime, Docker daemon, and hardcoded security parameters.
type Config struct {
	ListenAddr            string
	DockerHost            string
	DockerAPIVersion      string
	AuthToken             string
	RuntimeImage          string
	OCIRuntime            string
	MemoryMB              int64
	WorkspaceMB           int64
	CPUs                  float64
	PidsLimit             int64
	TmpfsMB               int64
	FSizeMB               int64
	NoFile                int64
	DefaultTimeout        time.Duration
	MaxTimeout            time.Duration
	MaxConcurrency        int
	MaxRequestBytes       int64
	MaxOutputBytes        int
	MaxArtifactFiles      int
	MaxArtifactFileBytes  int64
	MaxArtifactsTotalByte int64
	GCInterval            time.Duration
}

// LoadConfig reads configuration from environment variables and validates required secrets.
func LoadConfig() (Config, error) {
	authToken := strings.TrimSpace(os.Getenv("SANDBOX_AUTH_TOKEN"))
	if authToken == "" {
		if tokenFile := strings.TrimSpace(os.Getenv("SANDBOX_AUTH_TOKEN_FILE")); tokenFile != "" {
			content, err := os.ReadFile(tokenFile)
			if err != nil {
				return Config{}, err
			}
			authToken = strings.TrimSpace(string(content))
		}
	}
	if authToken == "" {
		return Config{}, errors.New("SANDBOX_AUTH_TOKEN is required")
	}

	defaultTimeoutSec := envInt("SANDBOX_DEFAULT_TIMEOUT_SECONDS", 60, 1, 3600)
	maxTimeoutSec := envInt("SANDBOX_MAX_TIMEOUT_SECONDS", 180, defaultTimeoutSec, 3600)

	maxArtifactsTotalByte, err := resolveUnifiedMaxArtifactsTotalBytes(50*1024*1024, 1024, 200*1024*1024)
	if err != nil {
		return Config{}, err
	}

	cfg := Config{
		ListenAddr:            envString("LISTEN_ADDR", ":8090"),
		DockerHost:            envString("DOCKER_HOST", "unix:///var/run/docker.sock"),
		DockerAPIVersion:      strings.TrimPrefix(strings.TrimSpace(os.Getenv("DOCKER_API_VERSION")), "/"),
		AuthToken:             authToken,
		RuntimeImage:          envString("SANDBOX_RUNTIME_IMAGE", "athena-sandbox-runtime:latest"),
		OCIRuntime:            strings.TrimSpace(os.Getenv("SANDBOX_OCI_RUNTIME")),
		MemoryMB:              envInt64("SANDBOX_MEMORY_MB", 768, 64, 32768),
		WorkspaceMB:           envInt64("SANDBOX_WORKSPACE_MB", 256, 16, 4096),
		CPUs:                  envFloat("SANDBOX_CPUS", 1.0, 0.1, 32.0),
		PidsLimit:             envInt64("SANDBOX_PIDS_LIMIT", 64, 16, 4096),
		TmpfsMB:               envInt64("SANDBOX_TMPFS_MB", 128, 16, 4096),
		FSizeMB:               envInt64("SANDBOX_FSIZE_MB", 50, 1, 2048),
		NoFile:                envInt64("SANDBOX_NOFILE", 256, 32, 8192),
		DefaultTimeout:        time.Duration(defaultTimeoutSec) * time.Second,
		MaxTimeout:            time.Duration(maxTimeoutSec) * time.Second,
		MaxConcurrency:        envInt("SANDBOX_MAX_CONCURRENCY", 4, 1, 64),
		MaxRequestBytes:       envInt64("SANDBOX_MAX_REQUEST_BYTES", 112*1024*1024, 1024*1024, 256*1024*1024),
		MaxOutputBytes:        envInt("SANDBOX_MAX_OUTPUT_BYTES", 512*1024, 1024, 8*1024*1024),
		MaxArtifactFiles:      envInt("SANDBOX_MAX_ARTIFACT_FILES", 10, 1, 100),
		MaxArtifactFileBytes:  envInt64("SANDBOX_MAX_ARTIFACT_FILE_BYTES", 20*1024*1024, 1024, 100*1024*1024),
		MaxArtifactsTotalByte: maxArtifactsTotalByte,
		GCInterval:            time.Duration(envInt("SANDBOX_GC_INTERVAL_SECONDS", 60, 5, 3600)) * time.Second,
	}
	return cfg, nil
}

// resolveUnifiedMaxArtifactsTotalBytes reads SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES and/or
// ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES so gateway and backend can share one source of truth,
// failing fast at startup if both are explicitly set to conflicting values.
func resolveUnifiedMaxArtifactsTotalBytes(fallback, minVal, maxVal int64) (int64, error) {
	rawGateway := strings.TrimSpace(os.Getenv("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES"))
	rawShared := strings.TrimSpace(os.Getenv("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES"))

	if rawGateway != "" && rawShared != "" {
		gwVal := envInt64("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", fallback, minVal, maxVal)
		sharedVal := envInt64("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", fallback, minVal, maxVal)
		if gwVal != sharedVal {
			return 0, errors.New("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES and ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES must match")
		}
		return gwVal, nil
	}
	if rawShared != "" {
		return envInt64("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", fallback, minVal, maxVal), nil
	}
	return envInt64("SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", fallback, minVal, maxVal), nil
}

func envString(key, fallback string) string {
	val := strings.TrimSpace(os.Getenv(key))
	if val == "" {
		return fallback
	}
	return val
}

func envInt(key string, fallback, minVal, maxVal int) int {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return fallback
	}
	parsed, err := strconv.Atoi(raw)
	if err != nil {
		return fallback
	}
	if parsed < minVal {
		return minVal
	}
	if parsed > maxVal {
		return maxVal
	}
	return parsed
}

func envInt64(key string, fallback, minVal, maxVal int64) int64 {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return fallback
	}
	parsed, err := strconv.ParseInt(raw, 10, 64)
	if err != nil {
		return fallback
	}
	if parsed < minVal {
		return minVal
	}
	if parsed > maxVal {
		return maxVal
	}
	return parsed
}

func envFloat(key string, fallback, minVal, maxVal float64) float64 {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return fallback
	}
	parsed, err := strconv.ParseFloat(raw, 64)
	if err != nil {
		return fallback
	}
	if parsed < minVal {
		return minVal
	}
	if parsed > maxVal {
		return maxVal
	}
	return parsed
}
