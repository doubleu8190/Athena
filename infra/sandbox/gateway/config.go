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
	IdempotencyTTL        time.Duration
	IdempotencyStoreDir   string
	IdempotencyMaxEntries int
	IdempotencyMaxBytes   int64
}

func defaultConfig() Config {
	return Config{
		ListenAddr:            ":8090",
		DockerHost:            "unix:///var/run/docker.sock",
		RuntimeImage:          "athena-sandbox-runtime:latest",
		MemoryMB:              768,
		WorkspaceMB:           256,
		CPUs:                  1.0,
		PidsLimit:             64,
		TmpfsMB:               128,
		FSizeMB:               50,
		NoFile:                256,
		DefaultTimeout:        60 * time.Second,
		MaxTimeout:            180 * time.Second,
		MaxConcurrency:        4,
		MaxInflightRequests:   8,
		MaxInflightBytes:      256 * 1024 * 1024,
		ConcurrencyWait:       5 * time.Second,
		LifecycleOverhead:     30 * time.Second,
		AttachTimeout:         10 * time.Second,
		MaxRequestBytes:       112 * 1024 * 1024,
		MaxOutputBytes:        512 * 1024,
		MaxLogStreamBytes:     8 * 1024 * 1024,
		MaxStagingBytes:       128 * 1024 * 1024,
		LogDriver:             "json-file",
		LogMaxSize:            "10m",
		LogMaxFile:            "2",
		MaxArtifactFiles:      10,
		MaxArtifactFileBytes:  20 * 1024 * 1024,
		MaxArtifactsTotalByte: 50 * 1024 * 1024,
		GCInterval:            60 * time.Second,
		IdempotencyTTL:        defaultIdempotencyTTL,
		IdempotencyStoreDir:   "",
		IdempotencyMaxEntries: defaultIdempotencyMaxEntries,
		IdempotencyMaxBytes:   defaultIdempotencyMaxBytes,
	}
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

	def := defaultConfig()
	defaultTimeoutSec := envInt("SANDBOX_DEFAULT_TIMEOUT_SECONDS", int(def.DefaultTimeout.Seconds()), 1, 3600)
	maxTimeoutSec := envInt("SANDBOX_MAX_TIMEOUT_SECONDS", int(def.MaxTimeout.Seconds()), defaultTimeoutSec, 3600)

	maxArtifactsTotalByte, err := resolveUnifiedMaxArtifactsTotalBytes(def.MaxArtifactsTotalByte, 1024, 200*1024*1024)
	if err != nil {
		return Config{}, err
	}

	maxConcurrency := envInt("SANDBOX_MAX_CONCURRENCY", def.MaxConcurrency, 1, 64)
	maxRequestBytes := envInt64("SANDBOX_MAX_REQUEST_BYTES", def.MaxRequestBytes, 1024*1024, 256*1024*1024)
	maxOutputBytes := envInt("SANDBOX_MAX_OUTPUT_BYTES", def.MaxOutputBytes, 1024, 8*1024*1024)
	idempotencyTTLSeconds := envInt(
		"SANDBOX_IDEMPOTENCY_TTL_SECONDS",
		int(def.IdempotencyTTL.Seconds()),
		60,
		30*24*3600,
	)
	ociRuntime := strings.TrimSpace(os.Getenv("SANDBOX_OCI_RUNTIME"))
	requireOCIRuntime := envBool("SANDBOX_REQUIRE_OCI_RUNTIME", false)
	if requireOCIRuntime && ociRuntime == "" {
		return Config{}, errors.New("SANDBOX_OCI_RUNTIME is required when SANDBOX_REQUIRE_OCI_RUNTIME=true")
	}

	cfg := Config{
		ListenAddr:            envString("LISTEN_ADDR", def.ListenAddr),
		DockerHost:            envString("DOCKER_HOST", def.DockerHost),
		DockerAPIVersion:      strings.TrimPrefix(strings.TrimSpace(os.Getenv("DOCKER_API_VERSION")), "/"),
		AuthToken:             authToken,
		RuntimeImage:          envString("SANDBOX_RUNTIME_IMAGE", def.RuntimeImage),
		OCIRuntime:            ociRuntime,
		RequireOCIRuntime:     requireOCIRuntime,
		MemoryMB:              envInt64("SANDBOX_MEMORY_MB", def.MemoryMB, 64, 32768),
		WorkspaceMB:           envInt64("SANDBOX_WORKSPACE_MB", def.WorkspaceMB, 16, 4096),
		CPUs:                  envFloat("SANDBOX_CPUS", def.CPUs, 0.1, 32.0),
		PidsLimit:             envInt64("SANDBOX_PIDS_LIMIT", def.PidsLimit, 16, 4096),
		TmpfsMB:               envInt64("SANDBOX_TMPFS_MB", def.TmpfsMB, 16, 4096),
		FSizeMB:               envInt64("SANDBOX_FSIZE_MB", def.FSizeMB, 1, 2048),
		NoFile:                envInt64("SANDBOX_NOFILE", def.NoFile, 32, 8192),
		DefaultTimeout:        time.Duration(defaultTimeoutSec) * time.Second,
		MaxTimeout:            time.Duration(maxTimeoutSec) * time.Second,
		MaxConcurrency:        maxConcurrency,
		MaxInflightRequests:   envInt("SANDBOX_MAX_INFLIGHT_REQUESTS", maxConcurrency*2, maxConcurrency, 256),
		MaxInflightBytes:      envInt64("SANDBOX_MAX_INFLIGHT_BYTES", def.MaxInflightBytes, maxRequestBytes, 2*1024*1024*1024),
		ConcurrencyWait:       time.Duration(envInt("SANDBOX_CONCURRENCY_WAIT_SECONDS", int(def.ConcurrencyWait.Seconds()), 1, 60)) * time.Second,
		LifecycleOverhead:     time.Duration(envInt("SANDBOX_LIFECYCLE_OVERHEAD_SECONDS", int(def.LifecycleOverhead.Seconds()), 5, 300)) * time.Second,
		AttachTimeout:         time.Duration(envInt("SANDBOX_ATTACH_TIMEOUT_SECONDS", int(def.AttachTimeout.Seconds()), 1, 60)) * time.Second,
		MaxRequestBytes:       maxRequestBytes,
		MaxOutputBytes:        maxOutputBytes,
		MaxLogStreamBytes:     envInt64("SANDBOX_MAX_LOG_STREAM_BYTES", def.MaxLogStreamBytes, int64(maxOutputBytes), 128*1024*1024),
		MaxStagingBytes:       envInt64("SANDBOX_MAX_STAGING_BYTES", def.MaxStagingBytes, 1024*1024, 512*1024*1024),
		LogDriver:             envString("SANDBOX_LOG_DRIVER", def.LogDriver),
		LogMaxSize:            envString("SANDBOX_LOG_MAX_SIZE", def.LogMaxSize),
		LogMaxFile:            envString("SANDBOX_LOG_MAX_FILE", def.LogMaxFile),
		MaxArtifactFiles:      envInt("SANDBOX_MAX_ARTIFACT_FILES", def.MaxArtifactFiles, 1, 100),
		MaxArtifactFileBytes:  envInt64("SANDBOX_MAX_ARTIFACT_FILE_BYTES", def.MaxArtifactFileBytes, 1024, 100*1024*1024),
		MaxArtifactsTotalByte: maxArtifactsTotalByte,
		GCInterval:            time.Duration(envInt("SANDBOX_GC_INTERVAL_SECONDS", int(def.GCInterval.Seconds()), 5, 3600)) * time.Second,
		IdempotencyTTL:        time.Duration(idempotencyTTLSeconds) * time.Second,
		IdempotencyStoreDir:   envString("SANDBOX_IDEMPOTENCY_DIR", def.IdempotencyStoreDir),
		IdempotencyMaxEntries: envInt("SANDBOX_IDEMPOTENCY_MAX_ENTRIES", def.IdempotencyMaxEntries, 1, 100000),
		IdempotencyMaxBytes:   envInt64("SANDBOX_IDEMPOTENCY_MAX_BYTES", def.IdempotencyMaxBytes, 1024, 16*1024*1024*1024),
	}
	return cfg.withDefaults(), nil
}

func posOr[T ~int | ~int64](v, fallback T) T {
	if v <= 0 {
		return fallback
	}
	return v
}

// withDefaults fills zero-valued fields so test configs constructed directly get safe defaults.
func (c Config) withDefaults() Config {
	def := defaultConfig()
	c.MaxConcurrency = posOr(c.MaxConcurrency, def.MaxConcurrency)
	c.MaxInflightRequests = posOr(c.MaxInflightRequests, c.MaxConcurrency*2)
	c.MaxRequestBytes = posOr(c.MaxRequestBytes, def.MaxRequestBytes)
	c.MaxInflightBytes = posOr(c.MaxInflightBytes, max(def.MaxInflightBytes, c.MaxRequestBytes))
	c.ConcurrencyWait = posOr(c.ConcurrencyWait, def.ConcurrencyWait)
	c.LifecycleOverhead = posOr(c.LifecycleOverhead, def.LifecycleOverhead)
	c.AttachTimeout = posOr(c.AttachTimeout, def.AttachTimeout)
	c.MaxOutputBytes = posOr(c.MaxOutputBytes, def.MaxOutputBytes)
	c.MaxLogStreamBytes = posOr(c.MaxLogStreamBytes, max(def.MaxLogStreamBytes, int64(c.MaxOutputBytes)))
	c.MaxStagingBytes = posOr(c.MaxStagingBytes, def.MaxStagingBytes)
	if strings.TrimSpace(c.LogDriver) == "" {
		c.LogDriver = def.LogDriver
	}
	if strings.TrimSpace(c.LogMaxSize) == "" {
		c.LogMaxSize = def.LogMaxSize
	}
	if strings.TrimSpace(c.LogMaxFile) == "" {
		c.LogMaxFile = def.LogMaxFile
	}
	if c.IdempotencyTTL <= 0 {
		c.IdempotencyTTL = def.IdempotencyTTL
	}
	c.IdempotencyStoreDir = strings.TrimSpace(c.IdempotencyStoreDir)
	c.IdempotencyMaxEntries = posOr(c.IdempotencyMaxEntries, def.IdempotencyMaxEntries)
	c.IdempotencyMaxBytes = posOr(c.IdempotencyMaxBytes, def.IdempotencyMaxBytes)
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
	if val := strings.TrimSpace(os.Getenv(key)); val != "" {
		return val
	}
	return fallback
}

func envNum[T int | int64 | float64](key string, fallback, minVal, maxVal T, parse func(string) (T, error)) T {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return fallback
	}
	parsed, err := parse(raw)
	if err != nil {
		return fallback
	}
	return min(max(parsed, minVal), maxVal)
}

func envInt(key string, fallback, minVal, maxVal int) int {
	return envNum(key, fallback, minVal, maxVal, strconv.Atoi)
}

func envInt64(key string, fallback, minVal, maxVal int64) int64 {
	return envNum(key, fallback, minVal, maxVal, func(s string) (int64, error) {
		return strconv.ParseInt(s, 10, 64)
	})
}

func envFloat(key string, fallback, minVal, maxVal float64) float64 {
	return envNum(key, fallback, minVal, maxVal, func(s string) (float64, error) {
		return strconv.ParseFloat(s, 64)
	})
}

func envBool(key string, fallback bool) bool {
	switch strings.ToLower(strings.TrimSpace(os.Getenv(key))) {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return fallback
	}
}
