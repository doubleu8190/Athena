package config

import (
	"errors"
	"fmt"
	"math"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

const (
	DefaultDatabasePoolSize           = 5
	DefaultDatabaseMaxOverflow        = 10
	DefaultKnowledgeSemanticMinScore  = 0.35
	DefaultKnowledgeOwnerConcurrency  = 2
	DefaultKnowledgeWorkerConcurrency = 2
	MaxKnowledgeWorkerConcurrency     = 16
)

var (
	envVarNamePattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	bucketPattern     = regexp.MustCompile(`^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$`)
	hostLabelPattern  = regexp.MustCompile(`^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$`)
)

// EnvSource 抽象环境变量读取，便于单元测试注入。
type EnvSource func(string) (string, bool)

// OSEnvSource 从进程环境变量读取。
func OSEnvSource(key string) (string, bool) {
	return os.LookupEnv(key)
}

// MapEnvSource 从 map 构造 EnvSource（用于单测）。
func MapEnvSource(m map[string]string) EnvSource {
	return func(key string) (string, bool) {
		v, ok := m[key]
		return v, ok
	}
}

// IsProductionEnv 判断当前是否处于 ATHENA_ENV=production 生产运行环境。
func IsProductionEnv(src EnvSource) bool {
	if src == nil {
		src = OSEnvSource
	}
	v, _ := src("ATHENA_ENV")
	return strings.EqualFold(strings.TrimSpace(v), "production")
}

// EnvFlag 解析严格布尔环境变量，拒绝含糊配置。
func EnvFlag(name string, defaultVal bool, src EnvSource) (bool, error) {
	if src == nil {
		src = OSEnvSource
	}
	raw, ok := src(name)
	if !ok || strings.TrimSpace(raw) == "" {
		return defaultVal, nil
	}
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "1", "true", "yes", "on":
		return true, nil
	case "0", "false", "no", "off":
		return false, nil
	default:
		return false, fmt.Errorf("%s_invalid", name)
	}
}

// EnvInt 解析带边界约束的环境整数。
func EnvInt(name string, defaultVal, minVal int, maxVal *int, errorCode string, src EnvSource) (int, error) {
	if src == nil {
		src = OSEnvSource
	}
	code := errorCode
	if code == "" {
		code = name + "_invalid"
	}
	raw, ok := src(name)
	if !ok || strings.TrimSpace(raw) == "" {
		return defaultVal, nil
	}
	parsed, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil {
		return 0, errors.New(code)
	}
	if parsed < minVal || (maxVal != nil && parsed > *maxVal) {
		return 0, errors.New(code)
	}
	return parsed, nil
}

// EnvFloat 解析有界浮点环境变量，拒绝 NaN/Inf 与越界值。
func EnvFloat(name string, defaultVal, minVal, maxVal float64, errorCode string, src EnvSource) (float64, error) {
	if src == nil {
		src = OSEnvSource
	}
	code := errorCode
	if code == "" {
		code = strings.ToLower(name) + "_invalid"
	}
	raw, ok := src(name)
	if !ok || strings.TrimSpace(raw) == "" {
		return defaultVal, nil
	}
	parsed, err := strconv.ParseFloat(strings.TrimSpace(raw), 64)
	if err != nil || math.IsNaN(parsed) || math.IsInf(parsed, 0) || parsed < minVal || parsed > maxVal {
		return 0, errors.New(code)
	}
	return parsed, nil
}

// EnvCSVSet 解析逗号分隔的环境变量名白名单，拒绝空项与非法变量名。
func EnvCSVSet(name string, src EnvSource) ([]string, error) {
	if src == nil {
		src = OSEnvSource
	}
	raw, ok := src(name)
	if !ok || strings.TrimSpace(raw) == "" {
		return nil, nil
	}
	parts := strings.Split(raw, ",")
	seen := make(map[string]struct{}, len(parts))
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		trimmed := strings.TrimSpace(p)
		if trimmed == "" || !envVarNamePattern.MatchString(trimmed) {
			return nil, fmt.Errorf("%s_invalid", name)
		}
		if _, exists := seen[trimmed]; !exists {
			seen[trimmed] = struct{}{}
			out = append(out, trimmed)
		}
	}
	return out, nil
}

// NormalizeDatabaseURL 将 Python SQLAlchemy 风格的 postgresql+asyncpg:// 自动转换为 pgx 可识别的 postgresql://。
func NormalizeDatabaseURL(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if strings.HasPrefix(trimmed, "postgresql+asyncpg://") {
		return "postgresql://" + strings.TrimPrefix(trimmed, "postgresql+asyncpg://")
	}
	if strings.HasPrefix(trimmed, "postgresql+psycopg://") {
		return "postgresql://" + strings.TrimPrefix(trimmed, "postgresql+psycopg://")
	}
	return trimmed
}

// DatabaseSettings 数据库连接地址与有界连接池设置。
type DatabaseSettings struct {
	URL         string
	PoolSize    int
	MaxOverflow int
}

// RedisSettings 共享 Redis 连接设置。
type RedisSettings struct {
	URL string
}

// AuthSettings Cookie 安全、Origin 校验与登录模式开关。
type AuthSettings struct {
	CookieSecure  bool
	PublicOrigin  string
	MockEnabled   bool
	FeishuEnabled bool
}

// FeishuSettings 飞书开放平台配置。
type FeishuSettings struct {
	AppID       string
	AppSecret   string
	RedirectURI string
	BaseURL     string
}

// McpSettings MCP stdio 宿主环境变量白名单设置。
type McpSettings struct {
	StdioBaseEnvNames []string
}

// KnowledgeSettings 知识库查询与后台解析 Worker 设置。
type KnowledgeSettings struct {
	SemanticMinScore  float64
	OCRCacheRoot      string
	OwnerConcurrency  int
	WorkerConcurrency int
}

// FileSkillSettings 技能脚本运行时路径设置。
type FileSkillSettings struct {
	PythonExecutable string
	TempRoot         string
}

// ObjectStorageConfig 统一对象存储（S3 / MinIO）单套配置。
type ObjectStorageConfig struct {
	Endpoint  string
	AccessKey string
	SecretKey string
	Bucket    string
	Secure    bool
}

// EmbeddingSettings 远程 OpenAI 兼容 Embedding 配置。
type EmbeddingSettings struct {
	BaseURL        string
	APIKey         string
	Model          string
	Dimensions     int
	SendDimensions bool
	TimeoutSeconds float64
	BatchSize      int
}

type SandboxSettings struct {
	Enabled           bool
	Mode              string
	Endpoint          string
	AuthToken         string
	TimeoutSeconds    int
	MaxTimeoutSeconds int
}

type RerankSettings struct {
	BaseURL        string
	APIKey         string
	Model          string
	CandidateLimit int
	MinScore       float64
	TimeoutSeconds float64
	MaxRetries     int
}

// RunWorkerSettings Run 异步执行 Worker 并发与租约配置。
type RunWorkerSettings struct {
	Concurrency      int
	LeaseSeconds     int
	HeartbeatSeconds int
	ExecutionSeconds int
	CancelPollSecs   int
	QueuePollSecs    int
	ReclaimSecs      int
	ToolTimeoutSecs  float64
	ToolConcurrency  int
}

// Settings 聚合进程级配置。
type Settings struct {
	Env        string
	Production bool
	LogLevel   string
	HTTPAddr   string

	Database  DatabaseSettings
	Redis     RedisSettings
	Auth      AuthSettings
	Feishu    FeishuSettings
	MCP       McpSettings
	Knowledge KnowledgeSettings
	FileSkill FileSkillSettings
	Storage   *ObjectStorageConfig
	Embedding EmbeddingSettings
	Rerank    RerankSettings
	Sandbox   SandboxSettings
	RunWorker RunWorkerSettings
}

// LoadFromEnv 从环境变量加载并校验全量配置。
func LoadFromEnv(src EnvSource) (*Settings, error) {
	if src == nil {
		src = OSEnvSource
	}
	envRaw, _ := src("ATHENA_ENV")
	envName := strings.ToLower(strings.TrimSpace(envRaw))
	if envName == "" {
		envName = "development"
	}
	isProd := envName == "production"

	logLevelRaw, _ := src("ATHENA_LOG_LEVEL")
	logLevel := strings.ToUpper(strings.TrimSpace(logLevelRaw))
	if logLevel == "" {
		logLevel = "INFO"
	}

	httpAddrRaw, _ := src("ATHENA_HTTP_ADDR")
	httpAddr := strings.TrimSpace(httpAddrRaw)
	if httpAddr == "" {
		httpAddr = "0.0.0.0:8000"
	}

	dbURLRaw, _ := src("ATHENA_DATABASE_URL")
	poolSize, err := EnvInt("ATHENA_DATABASE_POOL_SIZE", DefaultDatabasePoolSize, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	maxOverflow, err := EnvInt("ATHENA_DATABASE_MAX_OVERFLOW", DefaultDatabaseMaxOverflow, 0, nil, "", src)
	if err != nil {
		return nil, err
	}

	redisURLRaw, _ := src("ATHENA_REDIS_URL")

	cookieSecure, err := EnvFlag("ATHENA_COOKIE_SECURE", false, src)
	if err != nil {
		return nil, err
	}
	publicOriginRaw, _ := src("ATHENA_PUBLIC_ORIGIN")
	mockEnabled, err := EnvFlag("ATHENA_AUTH_MOCK_ENABLED", false, src)
	if err != nil {
		return nil, err
	}
	feishuEnabled, err := EnvFlag("ATHENA_FEISHU_ENABLED", false, src)
	if err != nil {
		return nil, err
	}

	feishuAppID, _ := src("ATHENA_FEISHU_APP_ID")
	feishuAppSecret, _ := src("ATHENA_FEISHU_APP_SECRET")
	feishuRedirectURI, _ := src("ATHENA_FEISHU_REDIRECT_URI")
	feishuBaseURL, _ := src("ATHENA_FEISHU_BASE_URL")
	if strings.TrimSpace(feishuBaseURL) == "" {
		feishuBaseURL = "https://open.feishu.cn"
	}

	stdioEnvNames, err := EnvCSVSet("ATHENA_MCP_STDIO_BASE_ENV_NAMES", src)
	if err != nil {
		return nil, err
	}

	semanticMinScore, err := EnvFloat("ATHENA_KNOWLEDGE_SEMANTIC_MIN_SCORE", DefaultKnowledgeSemanticMinScore, 0.0, 1.0, "", src)
	if err != nil {
		return nil, err
	}
	ocrCacheRoot, _ := src("ATHENA_KNOWLEDGE_OCR_CACHE_ROOT")
	ownerConc, err := EnvInt("ATHENA_KNOWLEDGE_OWNER_CONCURRENCY", DefaultKnowledgeOwnerConcurrency, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	maxKW := MaxKnowledgeWorkerConcurrency
	workerConc, err := EnvInt("ATHENA_KNOWLEDGE_WORKER_CONCURRENCY", DefaultKnowledgeWorkerConcurrency, 1, &maxKW, "knowledge_worker_concurrency_invalid", src)
	if err != nil {
		return nil, err
	}

	skillPy, _ := src("ATHENA_SKILL_PYTHON_EXECUTABLE")
	if strings.TrimSpace(skillPy) == "" {
		skillPy = "python3"
	}
	skillTemp, _ := src("ATHENA_SKILL_TEMP_ROOT")
	if strings.TrimSpace(skillTemp) == "" {
		skillTemp = filepath.Join(os.TempDir(), "athena-skill-executions")
	}

	var storageCfg *ObjectStorageConfig
	if HasObjectStorageEnv(src) {
		cfg, err := LoadObjectStorageConfig(src)
		if err != nil {
			return nil, err
		}
		storageCfg = cfg
	}

	embBaseURL, _ := src("ATHENA_EMBEDDING_BASE_URL")
	embAPIKey, _ := src("ATHENA_EMBEDDING_API_KEY")
	embModel, _ := src("ATHENA_EMBEDDING_MODEL")
	if strings.TrimSpace(embModel) == "" {
		embModel = "BAAI/bge-m3"
	}
	embDims, err := EnvInt("ATHENA_EMBEDDING_DIMENSIONS", 1024, 1, nil, "embedding_dimensions_invalid", src)
	if err != nil {
		return nil, err
	}
	embSendDims, err := EnvFlag("ATHENA_EMBEDDING_SEND_DIMENSIONS", true, src)
	if err != nil {
		return nil, err
	}
	embTimeout, err := EnvFloat("ATHENA_EMBEDDING_TIMEOUT_SECONDS", 30.0, 0.1, 600.0, "", src)
	if err != nil {
		return nil, err
	}
	embBatch, err := EnvInt("ATHENA_EMBEDDING_BATCH_SIZE", 32, 1, nil, "", src)
	if err != nil {
		return nil, err
	}

	sandboxEnabled, err := EnvFlag("ATHENA_SANDBOX_TOOL_ENABLED", false, src)
	if err != nil {
		return nil, err
	}
	sandboxMode, _ := src("ATHENA_SANDBOX_MODE")
	sandboxEndpoint, _ := src("ATHENA_SANDBOX_ENDPOINT")
	sandboxToken, _ := src("ATHENA_SANDBOX_AUTH_TOKEN")
	maxSandboxTimeout := 3600
	sandboxTimeout, err := EnvInt("ATHENA_SANDBOX_TIMEOUT_SECONDS", 60, 1, &maxSandboxTimeout, "", src)
	if err != nil {
		return nil, err
	}
	sandboxMaxTimeout, err := EnvInt("ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS", 180, 1, &maxSandboxTimeout, "", src)
	if err != nil {
		return nil, err
	}

	rerankBaseURL, _ := src("ATHENA_RERANK_BASE_URL")
	rerankAPIKey, _ := src("ATHENA_RERANK_API_KEY")
	rerankModel, hasRerankModel := src("ATHENA_RERANK_MODEL")
	if !hasRerankModel {
		rerankModel = "BAAI/bge-reranker-v2-m3"
	}
	rerankLimit, err := EnvInt("ATHENA_RERANK_CANDIDATE_LIMIT", 32, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rerankMinScore, err := EnvFloat("ATHENA_RERANK_MIN_SCORE", 0.2, -1e308, 1e308, "", src)
	if err != nil {
		return nil, err
	}
	rerankTimeout, err := EnvFloat("ATHENA_RERANK_TIMEOUT_SECONDS", 15, 0.1, 300, "", src)
	if err != nil {
		return nil, err
	}
	rerankRetries, err := EnvInt("ATHENA_RERANK_MAX_RETRIES", 1, 0, nil, "", src)
	if err != nil {
		return nil, err
	}

	rwConc, err := EnvInt("ATHENA_RUN_WORKER_CONCURRENCY", 4, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwLease, err := EnvInt("ATHENA_RUN_LEASE_SECONDS", 30, 5, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwHB, err := EnvInt("ATHENA_RUN_HEARTBEAT_SECONDS", 5, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwExec, err := EnvInt("ATHENA_RUN_EXECUTION_SECONDS", 300, 10, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwCancelPoll, err := EnvInt("ATHENA_RUN_CANCEL_POLL_SECONDS", 1, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwQueuePoll, err := EnvInt("ATHENA_RUN_QUEUE_POLL_SECONDS", 1, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwReclaim, err := EnvInt("ATHENA_RUN_RECLAIM_SECONDS", 5, 1, nil, "", src)
	if err != nil {
		return nil, err
	}
	rwToolTimeout, err := EnvFloat("ATHENA_RUN_TOOL_TIMEOUT_SECONDS", 30.0, 0.5, 600.0, "", src)
	if err != nil {
		return nil, err
	}
	rwToolConc, err := EnvInt("ATHENA_RUN_TOOL_CONCURRENCY", 4, 1, nil, "", src)
	if err != nil {
		return nil, err
	}

	return &Settings{
		Env:        envName,
		Production: isProd,
		LogLevel:   logLevel,
		HTTPAddr:   httpAddr,
		Database: DatabaseSettings{
			URL:         NormalizeDatabaseURL(dbURLRaw),
			PoolSize:    poolSize,
			MaxOverflow: maxOverflow,
		},
		Redis: RedisSettings{
			URL: strings.TrimSpace(redisURLRaw),
		},
		Auth: AuthSettings{
			CookieSecure:  cookieSecure,
			PublicOrigin:  strings.TrimSpace(publicOriginRaw),
			MockEnabled:   mockEnabled,
			FeishuEnabled: feishuEnabled,
		},
		Feishu: FeishuSettings{
			AppID:       strings.TrimSpace(feishuAppID),
			AppSecret:   strings.TrimSpace(feishuAppSecret),
			RedirectURI: strings.TrimSpace(feishuRedirectURI),
			BaseURL:     strings.TrimSpace(feishuBaseURL),
		},
		MCP: McpSettings{
			StdioBaseEnvNames: stdioEnvNames,
		},
		Knowledge: KnowledgeSettings{
			SemanticMinScore:  semanticMinScore,
			OCRCacheRoot:      strings.TrimSpace(ocrCacheRoot),
			OwnerConcurrency:  ownerConc,
			WorkerConcurrency: workerConc,
		},
		FileSkill: FileSkillSettings{
			PythonExecutable: strings.TrimSpace(skillPy),
			TempRoot:         strings.TrimSpace(skillTemp),
		},
		Storage: storageCfg,
		Embedding: EmbeddingSettings{
			BaseURL:        strings.TrimSpace(embBaseURL),
			APIKey:         strings.TrimSpace(embAPIKey),
			Model:          strings.TrimSpace(embModel),
			Dimensions:     embDims,
			SendDimensions: embSendDims,
			TimeoutSeconds: embTimeout,
			BatchSize:      embBatch,
		},
		Sandbox: SandboxSettings{
			Enabled: sandboxEnabled, Mode: strings.ToLower(strings.TrimSpace(sandboxMode)),
			Endpoint: strings.TrimSpace(sandboxEndpoint), AuthToken: strings.TrimSpace(sandboxToken),
			TimeoutSeconds: sandboxTimeout, MaxTimeoutSeconds: sandboxMaxTimeout,
		},
		Rerank: RerankSettings{
			BaseURL: strings.TrimSpace(rerankBaseURL), APIKey: strings.TrimSpace(rerankAPIKey), Model: strings.TrimSpace(rerankModel),
			CandidateLimit: min(80, rerankLimit), MinScore: rerankMinScore,
			TimeoutSeconds: rerankTimeout, MaxRetries: min(3, rerankRetries),
		},
		RunWorker: RunWorkerSettings{
			Concurrency:      rwConc,
			LeaseSeconds:     rwLease,
			HeartbeatSeconds: rwHB,
			ExecutionSeconds: rwExec,
			CancelPollSecs:   rwCancelPoll,
			QueuePollSecs:    rwQueuePoll,
			ReclaimSecs:      rwReclaim,
			ToolTimeoutSecs:  rwToolTimeout,
			ToolConcurrency:  rwToolConc,
		},
	}, nil
}

// ValidateProductionGuardrails 复刻生产环境启动期硬阻断护栏。
func (s *Settings) ValidateProductionGuardrails() error {
	if !s.Production {
		return nil
	}
	if s.Auth.MockEnabled {
		return errors.New("production_mock_auth_forbidden")
	}
	if s.Redis.URL == "" {
		return errors.New("production_redis_required")
	}
	if s.Auth.FeishuEnabled {
		if !strings.HasPrefix(strings.ToLower(s.Feishu.RedirectURI), "https://") {
			return errors.New("production_feishu_https_required")
		}
		if !s.Auth.CookieSecure {
			return errors.New("production_cookie_secure_required")
		}
	}
	return nil
}

// HasObjectStorageEnv 判断部署环境是否配置了任一 ATHENA_STORAGE_* 变量。
func HasObjectStorageEnv(src EnvSource) bool {
	if src == nil {
		src = OSEnvSource
	}
	for _, k := range []string{
		"ATHENA_STORAGE_ENDPOINT",
		"ATHENA_STORAGE_ACCESS_KEY",
		"ATHENA_STORAGE_SECRET_KEY",
		"ATHENA_STORAGE_BUCKET",
	} {
		if v, ok := src(k); ok && strings.TrimSpace(v) != "" {
			return true
		}
	}
	return false
}

// LoadObjectStorageConfig 解析并严格校验 ATHENA_STORAGE_* 配置。
func LoadObjectStorageConfig(src EnvSource) (*ObjectStorageConfig, error) {
	if src == nil {
		src = OSEnvSource
	}
	req := func(name string) (string, error) {
		v, ok := src(name)
		if !ok || strings.TrimSpace(v) == "" {
			return "", errors.New("storage_config_invalid")
		}
		return v, nil
	}
	endpoint, err := req("ATHENA_STORAGE_ENDPOINT")
	if err != nil {
		return nil, err
	}
	if err := ValidateStorageEndpoint(endpoint); err != nil {
		return nil, err
	}
	accessKey, err := req("ATHENA_STORAGE_ACCESS_KEY")
	if err != nil {
		return nil, err
	}
	secretKey, err := req("ATHENA_STORAGE_SECRET_KEY")
	if err != nil {
		return nil, err
	}
	bucket, err := req("ATHENA_STORAGE_BUCKET")
	if err != nil {
		return nil, err
	}
	if !ValidStorageBucket(bucket) {
		return nil, errors.New("storage_config_invalid")
	}
	secure, err := EnvFlag("ATHENA_STORAGE_SECURE", true, src)
	if err != nil {
		return nil, errors.New("storage_config_invalid")
	}
	return &ObjectStorageConfig{
		Endpoint:  endpoint,
		AccessKey: accessKey,
		SecretKey: secretKey,
		Bucket:    bucket,
		Secure:    secure,
	}, nil
}

// ValidateStorageEndpoint 严格校验 host[:port]，支持域名、IPv4 与方括号 IPv6，拒绝协议/路径/凭据。
func ValidateStorageEndpoint(endpoint string) error {
	if endpoint == "" {
		return errors.New("storage_config_invalid")
	}
	for _, r := range endpoint {
		if r < 32 || r == ' ' || r == '\t' || r == '\n' || r == '\r' || strings.ContainsRune("/\\?#@%", r) {
			return errors.New("storage_config_invalid")
		}
	}
	u, err := url.Parse("//" + endpoint)
	if err != nil || u.Host == "" || u.Path != "" || u.RawQuery != "" || u.Fragment != "" || u.User != nil {
		return errors.New("storage_config_invalid")
	}
	host := u.Hostname()
	if host == "" {
		return errors.New("storage_config_invalid")
	}
	if portStr := u.Port(); portStr != "" {
		port, err := strconv.Atoi(portStr)
		if err != nil || port < 1 || port > 65535 {
			return errors.New("storage_config_invalid")
		}
	} else {
		trailing := endpoint
		if strings.HasPrefix(endpoint, "[") {
			if idx := strings.LastIndex(endpoint, "]"); idx >= 0 {
				trailing = endpoint[idx+1:]
			}
		}
		if strings.Contains(trailing, ":") {
			return errors.New("storage_config_invalid")
		}
	}
	if strings.HasPrefix(endpoint, "[") {
		ip := net.ParseIP(host)
		if ip == nil || ip.To4() != nil {
			return errors.New("storage_config_invalid")
		}
		return nil
	}
	if ip := net.ParseIP(host); ip != nil {
		return nil
	}
	if len(host) > 253 {
		return errors.New("storage_config_invalid")
	}
	for _, label := range strings.Split(host, ".") {
		if !hostLabelPattern.MatchString(label) {
			return errors.New("storage_config_invalid")
		}
	}
	return nil
}

// ValidStorageBucket 校验符合 S3/MinIO 命名规范的存储桶名称。
func ValidStorageBucket(bucket string) bool {
	return bucketPattern.MatchString(bucket) && !strings.Contains(bucket, "..")
}
