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
	MaxInflightRequests   int
	MaxInflightBytes      int64
	ConcurrencyWait       time.Duration
	LifecycleOverhead     time.Duration
	AttachTimeout         time.Duration
	MaxRequestBytes       int64
	MaxOutputBytes        int
	MaxLogStreamBytes     int64
	MaxStagingBytes       int64
	LogDriver             string
	LogMaxSize            string
	LogMaxFile            string
	RequireOCIRuntime     bool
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

	maxConcurrency := envInt("SANDBOX_MAX_CONCURRENCY", 4, 1, 64)
	maxRequestBytes := envInt64("SANDBOX_MAX_REQUEST_BYTES", 112*1024*1024, 1024*1024, 256*1024*1024)
	maxOutputBytes := envInt("SANDBOX_MAX_OUTPUT_BYTES", 512*1024, 1024, 8*1024*1024)
	ociRuntime := strings.TrimSpace(os.Getenv("SANDBOX_OCI_RUNTIME"))
	requireOCIRuntime := envBool("SANDBOX_REQUIRE_OCI_RUNTIME", false)
	if requireOCIRuntime && ociRuntime == "" {
		return Config{}, errors.New("SANDBOX_OCI_RUNTIME is required when SANDBOX_REQUIRE_OCI_RUNTIME=true")
	}

	cfg := Config{
		ListenAddr:            envString("LISTEN_ADDR", ":8090"),
		DockerHost:            envString("DOCKER_HOST", "unix:///var/run/docker.sock"),
		DockerAPIVersion:      strings.TrimPrefix(strings.TrimSpace(os.Getenv("DOCKER_API_VERSION")), "/"),
		AuthToken:             authToken,
		RuntimeImage:          envString("SANDBOX_RUNTIME_IMAGE", "athena-sandbox-runtime:latest"),
		OCIRuntime:            ociRuntime,
		RequireOCIRuntime:     requireOCIRuntime,
		MemoryMB:              envInt64("SANDBOX_MEMORY_MB", 768, 64, 32768),
		WorkspaceMB:           envInt64("SANDBOX_WORKSPACE_MB", 256, 16, 4096),
		CPUs:                  envFloat("SANDBOX_CPUS", 1.0, 0.1, 32.0),
		PidsLimit:             envInt64("SANDBOX_PIDS_LIMIT", 64, 16, 4096),
		TmpfsMB:               envInt64("SANDBOX_TMPFS_MB", 128, 16, 4096),
		FSizeMB:               envInt64("SANDBOX_FSIZE_MB", 50, 1, 2048),
		NoFile:                envInt64("SANDBOX_NOFILE", 256, 32, 8192),
		DefaultTimeout:        time.Duration(defaultTimeoutSec) * time.Second,
		MaxTimeout:            time.Duration(maxTimeoutSec) * time.Second,
		MaxConcurrency:        maxConcurrency,
		MaxInflightRequests:   envInt("SANDBOX_MAX_INFLIGHT_REQUESTS", maxConcurrency*2, maxConcurrency, 256),
		MaxInflightBytes:      envInt64("SANDBOX_MAX_INFLIGHT_BYTES", 256*1024*1024, maxRequestBytes, 2*1024*1024*1024),
		ConcurrencyWait:       time.Duration(envInt("SANDBOX_CONCURRENCY_WAIT_SECONDS", 5, 1, 60)) * time.Second,
		LifecycleOverhead:     time.Duration(envInt("SANDBOX_LIFECYCLE_OVERHEAD_SECONDS", 30, 5, 300)) * time.Second,
		AttachTimeout:         time.Duration(envInt("SANDBOX_ATTACH_TIMEOUT_SECONDS", 10, 1, 60)) * time.Second,
		MaxRequestBytes:       maxRequestBytes,
		MaxOutputBytes:        maxOutputBytes,
		MaxLogStreamBytes:     envInt64("SANDBOX_MAX_LOG_STREAM_BYTES", 8*1024*1024, int64(maxOutputBytes), 128*1024*1024),
		MaxStagingBytes:       envInt64("SANDBOX_MAX_STAGING_BYTES", 128*1024*1024, 1024*1024, 512*1024*1024),
		LogDriver:             envString("SANDBOX_LOG_DRIVER", "json-file"),
		LogMaxSize:            envString("SANDBOX_LOG_MAX_SIZE", "10m"),
		LogMaxFile:            envString("SANDBOX_LOG_MAX_FILE", "2"),
		MaxArtifactFiles:      envInt("SANDBOX_MAX_ARTIFACT_FILES", 10, 1, 100),
		MaxArtifactFileBytes:  envInt64("SANDBOX_MAX_ARTIFACT_FILE_BYTES", 20*1024*1024, 1024, 100*1024*1024),
		MaxArtifactsTotalByte: maxArtifactsTotalByte,
		GCInterval:            time.Duration(envInt("SANDBOX_GC_INTERVAL_SECONDS", 60, 5, 3600)) * time.Second,
	}
	return cfg.withDefaults(), nil
}

// withDefaults fills zero-valued fields so test configs constructed directly get safe defaults.
func (c Config) withDefaults() Config {
	if c.MaxConcurrency <= 0 {
		c.MaxConcurrency = 4
	}
	if c.MaxInflightRequests <= 0 {
		c.MaxInflightRequests = c.MaxConcurrency * 2
	}
	if c.MaxRequestBytes <= 0 {
		c.MaxRequestBytes = 112 * 1024 * 1024
	}
	if c.MaxInflightBytes <= 0 {
		c.MaxInflightBytes = max(256*1024*1024, c.MaxRequestBytes)
	}
	if c.ConcurrencyWait <= 0 {
		c.ConcurrencyWait = 5 * time.Second
	}
	if c.LifecycleOverhead <= 0 {
		c.LifecycleOverhead = 30 * time.Second
	}
	if c.AttachTimeout <= 0 {
		c.AttachTimeout = 10 * time.Second
	}
	if c.MaxOutputBytes <= 0 {
		c.MaxOutputBytes = 512 * 1024
	}
	if c.MaxLogStreamBytes <= 0 {
		c.MaxLogStreamBytes = max(8*1024*1024, int64(c.MaxOutputBytes))
	}
	if c.MaxStagingBytes <= 0 {
		c.MaxStagingBytes = 128 * 1024 * 1024
	}
	if strings.TrimSpace(c.LogDriver) == "" {
		c.LogDriver = "json-file"
	}
	if strings.TrimSpace(c.LogMaxSize) == "" {
		c.LogMaxSize = "10m"
	}
	if strings.TrimSpace(c.LogMaxFile) == "" {
		c.LogMaxFile = "2"
	}
	return c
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

func envBool(key string, fallback bool) bool {
	raw := strings.ToLower(strings.TrimSpace(os.Getenv(key)))
	switch raw {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return fallback
	}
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

func envBool(key string, fallback bool) bool {
	raw := strings.ToLower(strings.TrimSpace(os.Getenv(key)))
	switch raw {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return fallback
	}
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

func envBool(key string, fallback bool) bool {
	raw := strings.ToLower(strings.TrimSpace(os.Getenv(key)))
	switch raw {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return fallback
	}
}
