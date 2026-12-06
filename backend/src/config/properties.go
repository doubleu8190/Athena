package config

import (
	"math"
	"os"
	"strconv"
	"strings"
	"time"
)

// AthenaProperties 对应 AthenaProperties.java，绑定 ATHENA_* 环境变量。
type AthenaProperties struct {
	HTTPAddr         string
	DatabaseURL      string
	DatabasePoolSize int
	LogLevel         string
	Env              string
	CookieSecure     bool
	PublicOrigin     string
	AuthMockEnabled  bool
	Redis            RedisProperties
	Feishu           FeishuProperties
	MCP              MCPProperties
	Skill            SkillProperties
	Sandbox          SandboxProperties
	Storage          StorageProperties
	Embedding        EmbeddingProperties
	Rerank           RerankProperties
	OCR              OCRProperties
	Workers          WorkersProperties
	Guardrails       GuardrailsProperties
	Security         SecurityProperties
}

func (p *AthenaProperties) IsProduction() bool {
	return strings.EqualFold(strings.TrimSpace(p.Env), "production")
}

type RedisProperties struct {
	URL string
}

type FeishuProperties struct {
	Enabled     bool
	AppID       string
	AppSecret   string
	RedirectURI string
	BaseURL     string
}

type MCPProperties struct {
	SecretKey         string
	SecretKeyVersion  int
	StdioBaseEnvNames string
}

type SkillProperties struct {
	PythonExecutable string
	TempRoot         string
}

type SandboxProperties struct {
	Mode                   string
	Endpoint               string
	AuthToken              string
	ToolEnabled            bool
	ToolRequiresApproval   bool
	TimeoutSeconds         int
	MaxTimeoutSeconds      int
	MaxInputTotalBytes     int64
	MaxArtifactBytes       int64
	MaxArtifactsTotalBytes int64
	MaxArtifacts           int
	InputDir               string
	OutputDir              string
	ParamsFile             string
}

type StorageProperties struct {
	Endpoint  string
	AccessKey string
	SecretKey string
	Bucket    string
	Secure    bool
}

type EmbeddingProperties struct {
	BaseURL        string
	APIKey         string
	Model          string
	Dimensions     int
	SendDimensions bool
	TimeoutSeconds float64
	BatchSize      int
}

type RerankProperties struct {
	BaseURL        string
	APIKey         string
	Model          string
	CandidateLimit int
	MinScore       *float64
	TimeoutSeconds float64
	MaxRetries     int
}

type OCRProperties struct {
	BaseURL          string
	APIKey           string
	TimeoutSeconds   float64
	MaxPagesPerBatch int
	MinTextChars     int
}

type WorkersProperties struct {
	Run       RunWorkerProperties
	Knowledge KnowledgeWorkerProperties
}

type RunWorkerProperties struct {
	Enabled            bool
	WorkerConcurrency  int
	LeaseSeconds       int
	HeartbeatSeconds   int
	ExecutionSeconds   int
	CancelPollSeconds  float64
	QueuePollSeconds   float64
	ReclaimSeconds     float64
	ToolTimeoutSeconds float64
	ToolConcurrency    int
	MaxToolRounds      int
}

// ResolveCancelPollInterval 解析取消轮询间隔，保底 50ms 避免高频率空转查询数据库。
func (r RunWorkerProperties) ResolveCancelPollInterval() time.Duration {
	if math.IsNaN(r.CancelPollSeconds) || math.IsInf(r.CancelPollSeconds, 0) || r.CancelPollSeconds <= 0 {
		return time.Second
	}
	pollMs := max(int64(50), int64(math.Round(r.CancelPollSeconds*1000.0)))
	return time.Duration(pollMs) * time.Millisecond
}

type KnowledgeWorkerProperties struct {
	Enabled           bool
	SemanticMinScore  float64
	OCRCacheRoot      string
	OwnerConcurrency  int
	WorkerConcurrency int
}

type GuardrailsProperties struct {
	Enabled bool
}

type SecurityProperties struct {
	IdentityBoundParams    map[string]string
	IdentitySpoofingPolicy string
}

func defaultIdentityBoundParams() map[string]string {
	return map[string]string{
		"operator_no":  "employee_no",
		"auditor_no":   "employee_no",
		"applicant_no": "employee_no",
		"requester_no": "employee_no",
	}
}

// LoadFromEnv 从环境变量加载 AthenaProperties，对应 AthenaEnvironmentPostProcessor + AthenaProperties。
func LoadFromEnv() *AthenaProperties {
	defaultRerankMin := 0.2
	props := &AthenaProperties{
		HTTPAddr:         envOrDefault("ATHENA_HTTP_ADDR", "0.0.0.0:8000"),
		DatabaseURL:      firstNonEmpty(os.Getenv("ATHENA_DATABASE_URL"), os.Getenv("DATABASE_URL")),
		DatabasePoolSize: envInt("ATHENA_DATABASE_POOL_SIZE", 20),
		LogLevel:         envOrDefault("ATHENA_LOG_LEVEL", "INFO"),
		Env:              envOrDefault("ATHENA_ENV", "development"),
		CookieSecure:     envBool("ATHENA_COOKIE_SECURE", false),
		PublicOrigin:     strings.TrimSpace(os.Getenv("ATHENA_PUBLIC_ORIGIN")),
		AuthMockEnabled:  envBool("ATHENA_AUTH_MOCK_ENABLED", false),
		Redis: RedisProperties{
			URL: firstNonEmpty(os.Getenv("ATHENA_REDIS_URL"), os.Getenv("REDIS_URL")),
		},
		Feishu: FeishuProperties{
			Enabled:     envBool("ATHENA_FEISHU_ENABLED", false),
			AppID:       strings.TrimSpace(os.Getenv("ATHENA_FEISHU_APP_ID")),
			AppSecret:   strings.TrimSpace(os.Getenv("ATHENA_FEISHU_APP_SECRET")),
			RedirectURI: strings.TrimSpace(os.Getenv("ATHENA_FEISHU_REDIRECT_URI")),
			BaseURL:     envOrDefault("ATHENA_FEISHU_BASE_URL", "https://open.feishu.cn"),
		},
		MCP: MCPProperties{
			SecretKey:         strings.TrimSpace(os.Getenv("ATHENA_MCP_SECRET_KEY")),
			SecretKeyVersion:  envInt("ATHENA_MCP_SECRET_KEY_VERSION", 1),
			StdioBaseEnvNames: strings.TrimSpace(os.Getenv("ATHENA_MCP_STDIO_BASE_ENV_NAMES")),
		},
		Skill: SkillProperties{
			PythonExecutable: strings.TrimSpace(os.Getenv("ATHENA_SKILL_PYTHON_EXECUTABLE")),
			TempRoot:         strings.TrimSpace(os.Getenv("ATHENA_SKILL_TEMP_ROOT")),
		},
		Sandbox: SandboxProperties{
			Mode:                   envOrDefault("ATHENA_SANDBOX_MODE", "local"),
			Endpoint:               strings.TrimSpace(os.Getenv("ATHENA_SANDBOX_ENDPOINT")),
			AuthToken:              strings.TrimSpace(os.Getenv("ATHENA_SANDBOX_AUTH_TOKEN")),
			ToolEnabled:            envBool("ATHENA_SANDBOX_TOOL_ENABLED", true),
			ToolRequiresApproval:   envBool("ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL", true),
			TimeoutSeconds:         envInt("ATHENA_SANDBOX_TIMEOUT_SECONDS", 60),
			MaxTimeoutSeconds:      envInt("ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS", 180),
			MaxInputTotalBytes:     envInt64("ATHENA_SANDBOX_MAX_INPUT_TOTAL_BYTES", 30*1024*1024),
			MaxArtifactBytes:       envInt64("ATHENA_SANDBOX_MAX_ARTIFACT_BYTES", 20*1024*1024),
			MaxArtifactsTotalBytes: envInt64("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", 50*1024*1024),
			MaxArtifacts:           envInt("ATHENA_SANDBOX_MAX_ARTIFACTS", 10),
			InputDir:               firstNonEmpty(os.Getenv("ATHENA_SANDBOX_INPUT_DIR"), os.Getenv("ATHENA_INPUTS_DIR")),
			OutputDir:              firstNonEmpty(os.Getenv("ATHENA_SANDBOX_OUTPUT_DIR"), os.Getenv("ATHENA_OUTPUTS_DIR")),
			ParamsFile:             firstNonEmpty(os.Getenv("ATHENA_SANDBOX_PARAMS_FILE"), os.Getenv("ATHENA_PARAMETERS_FILE")),
		},
		Storage: StorageProperties{
			Endpoint:  strings.TrimSpace(os.Getenv("ATHENA_STORAGE_ENDPOINT")),
			AccessKey: strings.TrimSpace(os.Getenv("ATHENA_STORAGE_ACCESS_KEY")),
			SecretKey: strings.TrimSpace(os.Getenv("ATHENA_STORAGE_SECRET_KEY")),
			Bucket:    strings.TrimSpace(os.Getenv("ATHENA_STORAGE_BUCKET")),
			Secure:    envBool("ATHENA_STORAGE_SECURE", true),
		},
		Embedding: EmbeddingProperties{
			BaseURL:        strings.TrimSpace(os.Getenv("ATHENA_EMBEDDING_BASE_URL")),
			APIKey:         strings.TrimSpace(os.Getenv("ATHENA_EMBEDDING_API_KEY")),
			Model:          envOrDefault("ATHENA_EMBEDDING_MODEL", "BAAI/bge-m3"),
			Dimensions:     envInt("ATHENA_EMBEDDING_DIMENSIONS", 1024),
			SendDimensions: envBool("ATHENA_EMBEDDING_SEND_DIMENSIONS", true),
			TimeoutSeconds: envFloat("ATHENA_EMBEDDING_TIMEOUT_SECONDS", 30.0),
			BatchSize:      envInt("ATHENA_EMBEDDING_BATCH_SIZE", 32),
		},
		Rerank: RerankProperties{
			BaseURL:        strings.TrimSpace(os.Getenv("ATHENA_RERANK_BASE_URL")),
			APIKey:         strings.TrimSpace(os.Getenv("ATHENA_RERANK_API_KEY")),
			Model:          envOrDefault("ATHENA_RERANK_MODEL", "BAAI/bge-reranker-v2-m3"),
			CandidateLimit: envInt("ATHENA_RERANK_CANDIDATE_LIMIT", 32),
			MinScore:       &defaultRerankMin,
			TimeoutSeconds: envFloat("ATHENA_RERANK_TIMEOUT_SECONDS", 15.0),
			MaxRetries:     envInt("ATHENA_RERANK_MAX_RETRIES", 1),
		},
		OCR: OCRProperties{
			BaseURL:          strings.TrimSpace(os.Getenv("ATHENA_OCR_BASE_URL")),
			APIKey:           strings.TrimSpace(os.Getenv("ATHENA_OCR_API_KEY")),
			TimeoutSeconds:   envFloat("ATHENA_OCR_TIMEOUT_SECONDS", 120.0),
			MaxPagesPerBatch: max(1, envInt("ATHENA_OCR_MAX_PAGES_PER_BATCH", 20)),
			MinTextChars:     max(0, envInt("ATHENA_OCR_MIN_TEXT_CHARS", 20)),
		},
		Workers: WorkersProperties{
			Run: RunWorkerProperties{
				Enabled:            envBool("ATHENA_RUN_WORKER_ENABLED", true),
				WorkerConcurrency:  envInt("ATHENA_RUN_WORKER_CONCURRENCY", 4),
				LeaseSeconds:       envInt("ATHENA_RUN_LEASE_SECONDS", 30),
				HeartbeatSeconds:   envInt("ATHENA_RUN_HEARTBEAT_SECONDS", 5),
				ExecutionSeconds:   envInt("ATHENA_RUN_EXECUTION_SECONDS", 300),
				CancelPollSeconds:  envFloat("ATHENA_RUN_CANCEL_POLL_SECONDS", 1.0),
				QueuePollSeconds:   envFloat("ATHENA_RUN_QUEUE_POLL_SECONDS", 1.0),
				ReclaimSeconds:     envFloat("ATHENA_RUN_RECLAIM_SECONDS", 5.0),
				ToolTimeoutSeconds: envFloat("ATHENA_RUN_TOOL_TIMEOUT_SECONDS", 30.0),
				ToolConcurrency:    envInt("ATHENA_RUN_TOOL_CONCURRENCY", 4),
				MaxToolRounds:      envInt("ATHENA_RUN_MAX_ROUNDS", 12),
			},
			Knowledge: KnowledgeWorkerProperties{
				Enabled:           envBool("ATHENA_KNOWLEDGE_WORKER_ENABLED", true),
				SemanticMinScore:  envFloat("ATHENA_KNOWLEDGE_SEMANTIC_MIN_SCORE", 0.35),
				OCRCacheRoot:      strings.TrimSpace(os.Getenv("ATHENA_KNOWLEDGE_OCR_CACHE_ROOT")),
				OwnerConcurrency:  envInt("ATHENA_KNOWLEDGE_OWNER_CONCURRENCY", 2),
				WorkerConcurrency: envInt("ATHENA_KNOWLEDGE_WORKER_CONCURRENCY", 2),
			},
		},
		Guardrails: GuardrailsProperties{
			Enabled: envBool("ATHENA_GUARDRAILS_ENABLED", true),
		},
		Security: SecurityProperties{
			IdentityBoundParams:    defaultIdentityBoundParams(),
			IdentitySpoofingPolicy: envOrDefault("ATHENA_SECURITY_IDENTITY_SPOOFING_POLICY", "override"),
		},
	}

	if rawMin, ok := os.LookupEnv("ATHENA_RERANK_MIN_SCORE"); ok {
		trimmed := strings.TrimSpace(rawMin)
		if trimmed == "" || strings.EqualFold(trimmed, "null") || strings.EqualFold(trimmed, "none") {
			props.Rerank.MinScore = nil
		} else if parsed, err := strconv.ParseFloat(trimmed, 64); err == nil {
			props.Rerank.MinScore = &parsed
		}
	}

	if port := strings.TrimSpace(os.Getenv("PORT")); port != "" && os.Getenv("ATHENA_HTTP_ADDR") == "" {
		props.HTTPAddr = "0.0.0.0:" + port
	}

	return props
}

func envOrDefault(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return ""
}

func envBool(key string, fallback bool) bool {
	v := strings.TrimSpace(os.Getenv(key))
	if v == "" {
		return fallback
	}
	b, err := strconv.ParseBool(v)
	if err != nil {
		return fallback
	}
	return b
}

func envInt(key string, fallback int) int {
	v := strings.TrimSpace(os.Getenv(key))
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return fallback
	}
	return n
}

func envInt64(key string, fallback int64) int64 {
	v := strings.TrimSpace(os.Getenv(key))
	if v == "" {
		return fallback
	}
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil {
		return fallback
	}
	return n
}

func envFloat(key string, fallback float64) float64 {
	v := strings.TrimSpace(os.Getenv(key))
	if v == "" {
		return fallback
	}
	f, err := strconv.ParseFloat(v, 64)
	if err != nil {
		return fallback
	}
	return f
}
