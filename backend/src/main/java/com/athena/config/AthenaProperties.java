package com.athena.config;

import com.athena.eval.enums.EvalToolExecutionMode;
import com.athena.sandbox.enums.SandboxMode;
import com.athena.security.enums.IdentitySpoofingPolicy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Athena 平台核心配置属性（绑定前缀 athena.*，兼容 ATHENA_* 环境变量）。
 */
@ConfigurationProperties(prefix = "athena")
public class AthenaProperties {

    private String env = "development";
    private boolean cookieSecure = false;
    private String publicOrigin;
    private boolean authMockEnabled = false;
    private RedisProperties redis = new RedisProperties();
    private FeishuProperties feishu = new FeishuProperties();
    private McpProperties mcp = new McpProperties();
    private SkillProperties skill = new SkillProperties();
    private SandboxProperties sandbox = new SandboxProperties();
    private StorageProperties storage = new StorageProperties();
    private EmbeddingProperties embedding = new EmbeddingProperties();
    private QdrantProperties qdrant = new QdrantProperties();
    private RerankProperties rerank = new RerankProperties();
    private OcrProperties ocr = new OcrProperties();
    private WorkersProperties workers = new WorkersProperties();
    private GuardrailsProperties guardrails = new GuardrailsProperties();
    private HttpClientProperties httpClient = new HttpClientProperties();
    private SecurityProperties security = new SecurityProperties();
    private RunStreamProperties runStream = new RunStreamProperties();
    private EvalProperties eval = new EvalProperties();
    private ToolProperties tool = new ToolProperties();

    public boolean isProduction() {
        return "production".equalsIgnoreCase(env != null ? env.trim() : "");
    }

    public String getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env = env;
    }

    public boolean isCookieSecure() {
        return cookieSecure;
    }

    public void setCookieSecure(boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    public String getPublicOrigin() {
        return publicOrigin;
    }

    public void setPublicOrigin(String publicOrigin) {
        this.publicOrigin = publicOrigin;
    }

    public boolean isAuthMockEnabled() {
        return authMockEnabled;
    }

    public void setAuthMockEnabled(boolean authMockEnabled) {
        this.authMockEnabled = authMockEnabled;
    }

    public RedisProperties getRedis() {
        return redis;
    }

    public void setRedis(RedisProperties redis) {
        this.redis = redis;
    }

    public FeishuProperties getFeishu() {
        return feishu;
    }

    public void setFeishu(FeishuProperties feishu) {
        this.feishu = feishu;
    }

    public McpProperties getMcp() {
        return mcp;
    }

    public void setMcp(McpProperties mcp) {
        this.mcp = mcp;
    }

    public SkillProperties getSkill() {
        return skill;
    }

    public void setSkill(SkillProperties skill) {
        this.skill = skill;
    }

    public SandboxProperties getSandbox() {
        return sandbox;
    }

    public void setSandbox(SandboxProperties sandbox) {
        this.sandbox = sandbox;
    }

    public StorageProperties getStorage() {
        return storage;
    }

    public void setStorage(StorageProperties storage) {
        this.storage = storage;
    }

    public EmbeddingProperties getEmbedding() {
        return embedding;
    }

    public void setEmbedding(EmbeddingProperties embedding) {
        this.embedding = embedding;
    }

    public QdrantProperties getQdrant() {
        return qdrant;
    }

    public void setQdrant(QdrantProperties qdrant) {
        this.qdrant = qdrant;
    }

    public static class QdrantProperties {
        private String url = "http://127.0.0.1:6333";
        private String apiKey = "";
        private String collection = "athena_knowledge_development";
        private String memoryCollection = "athena_memories_development";
        private int timeoutSeconds = 30;

        public String getUrl() {
            return url;
        }

        public void setUrl(String value) {
            url = value;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String value) {
            apiKey = value;
        }

        public String getCollection() {
            return collection;
        }

        public void setCollection(String value) {
            collection = value;
        }

        public String getMemoryCollection() {
            return memoryCollection;
        }

        public void setMemoryCollection(String value) {
            memoryCollection = value;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int value) {
            timeoutSeconds = value;
        }
    }

    public RerankProperties getRerank() {
        return rerank;
    }

    public void setRerank(RerankProperties rerank) {
        this.rerank = rerank;
    }

    public OcrProperties getOcr() {
        return ocr;
    }

    public void setOcr(OcrProperties ocr) {
        this.ocr = ocr != null ? ocr : new OcrProperties();
    }

    public WorkersProperties getWorkers() {
        return workers;
    }

    public void setWorkers(WorkersProperties workers) {
        this.workers = workers;
    }

    public GuardrailsProperties getGuardrails() {
        return guardrails;
    }

    public void setGuardrails(GuardrailsProperties guardrails) {
        this.guardrails = guardrails;
    }

    public static class RedisProperties {
        private String url;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }
    }

    public static class FeishuProperties {
        private boolean enabled = false;
        private String appId;
        private String appSecret;
        private String redirectUri;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getAppId() {
            return appId;
        }

        public void setAppId(String appId) {
            this.appId = appId;
        }

        public String getAppSecret() {
            return appSecret;
        }

        public void setAppSecret(String appSecret) {
            this.appSecret = appSecret;
        }

        public String getRedirectUri() {
            return redirectUri;
        }

        public void setRedirectUri(String redirectUri) {
            this.redirectUri = redirectUri;
        }
    }

    public static class McpProperties {
        private String secretKey;
        private int secretKeyVersion = 1;
        private String stdioBaseEnvNames;

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        public int getSecretKeyVersion() {
            return secretKeyVersion;
        }

        public void setSecretKeyVersion(int secretKeyVersion) {
            this.secretKeyVersion = secretKeyVersion;
        }

        public String getStdioBaseEnvNames() {
            return stdioBaseEnvNames;
        }

        public void setStdioBaseEnvNames(String stdioBaseEnvNames) {
            this.stdioBaseEnvNames = stdioBaseEnvNames;
        }
    }

    public static class SkillProperties {
        private String pythonExecutable;
        private String tempRoot;

        public String getPythonExecutable() {
            return pythonExecutable;
        }

        public void setPythonExecutable(String pythonExecutable) {
            this.pythonExecutable = pythonExecutable;
        }

        public String getTempRoot() {
            return tempRoot;
        }

        public void setTempRoot(String tempRoot) {
            this.tempRoot = tempRoot;
        }
    }

    /**
     * 沙盒执行配置。
     * 注意：默认 mode=local 仅用于本地开发运行受管技能脚本（skill_execute）；
     * 即时代码执行工具（sandbox_execute）仅在 mode=remote 且配置有效隔离网关 endpoint 与 authToken 时才开放。
     */
    public static class SandboxProperties {
        private SandboxMode mode = SandboxMode.LOCAL;
        private String endpoint;
        private String authToken;
        private boolean toolEnabled = true;
        private boolean toolRequiresApproval = true;
        private int timeoutSeconds = 60;
        private int maxTimeoutSeconds = 180;
        private long maxInputTotalBytes = 30L * 1024 * 1024;
        private long maxArtifactBytes = 20L * 1024 * 1024;
        private long maxArtifactsTotalBytes = 50L * 1024 * 1024;
        private int maxArtifacts = 10;

        public SandboxMode getMode() {
            return mode;
        }

        public void setMode(SandboxMode mode) {
            this.mode = mode != null ? mode : SandboxMode.LOCAL;
        }

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getAuthToken() {
            return authToken;
        }

        public void setAuthToken(String authToken) {
            this.authToken = authToken;
        }

        public boolean isToolEnabled() {
            return toolEnabled;
        }

        public void setToolEnabled(boolean toolEnabled) {
            this.toolEnabled = toolEnabled;
        }

        public boolean isToolRequiresApproval() {
            return toolRequiresApproval;
        }

        public void setToolRequiresApproval(boolean toolRequiresApproval) {
            this.toolRequiresApproval = toolRequiresApproval;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getMaxTimeoutSeconds() {
            return maxTimeoutSeconds;
        }

        public void setMaxTimeoutSeconds(int maxTimeoutSeconds) {
            this.maxTimeoutSeconds = maxTimeoutSeconds;
        }

        public long getMaxInputTotalBytes() {
            return maxInputTotalBytes;
        }

        public void setMaxInputTotalBytes(long maxInputTotalBytes) {
            this.maxInputTotalBytes = maxInputTotalBytes;
        }

        public long getMaxArtifactBytes() {
            return maxArtifactBytes;
        }

        public void setMaxArtifactBytes(long maxArtifactBytes) {
            this.maxArtifactBytes = maxArtifactBytes;
        }

        public long getMaxArtifactsTotalBytes() {
            return maxArtifactsTotalBytes;
        }

        public void setMaxArtifactsTotalBytes(long maxArtifactsTotalBytes) {
            this.maxArtifactsTotalBytes = maxArtifactsTotalBytes;
        }

        public int getMaxArtifacts() {
            return maxArtifacts;
        }

        public void setMaxArtifacts(int maxArtifacts) {
            this.maxArtifacts = maxArtifacts;
        }
    }

    public static class StorageProperties {
        private String endpoint;
        private String accessKey;
        private String secretKey;
        private String bucket;
        private boolean secure = true;

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getAccessKey() {
            return accessKey;
        }

        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        public String getBucket() {
            return bucket;
        }

        public void setBucket(String bucket) {
            this.bucket = bucket;
        }

        public boolean isSecure() {
            return secure;
        }

        public void setSecure(boolean secure) {
            this.secure = secure;
        }
    }

    public static class EmbeddingProperties {
        private String baseUrl;
        private String apiKey;
        private String model = "BAAI/bge-m3";
        private int dimensions = 1024;
        private boolean sendDimensions = true;
        private double timeoutSeconds = 30.0;
        private int batchSize = 32;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getDimensions() {
            return dimensions;
        }

        public void setDimensions(int dimensions) {
            this.dimensions = dimensions;
        }

        public boolean isSendDimensions() {
            return sendDimensions;
        }

        public void setSendDimensions(boolean sendDimensions) {
            this.sendDimensions = sendDimensions;
        }

        public double getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }
    }

    public static class RerankProperties {
        private String baseUrl;
        private String apiKey;
        private String model = "BAAI/bge-reranker-v2-m3";
        private int candidateLimit = 32;
        private Double minScore = 0.2;
        private double timeoutSeconds = 15.0;
        private int maxRetries = 1;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getCandidateLimit() {
            return candidateLimit;
        }

        public void setCandidateLimit(int candidateLimit) {
            this.candidateLimit = candidateLimit;
        }

        public Double getMinScore() {
            return minScore;
        }

        public void setMinScore(Double minScore) {
            this.minScore = minScore;
        }

        public double getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }
    }

    public static class OcrProperties {
        private String baseUrl;
        private String apiKey;
        private double timeoutSeconds = 120.0;
        private int maxPagesPerBatch = 20;
        private int minTextChars = 20;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public double getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getMaxPagesPerBatch() {
            return maxPagesPerBatch;
        }

        public void setMaxPagesPerBatch(int maxPagesPerBatch) {
            this.maxPagesPerBatch = Math.max(1, maxPagesPerBatch);
        }

        public int getMinTextChars() {
            return minTextChars;
        }

        public void setMinTextChars(int minTextChars) {
            this.minTextChars = Math.max(0, minTextChars);
        }
    }

    public static class WorkersProperties {
        private RunWorkerProperties run = new RunWorkerProperties();
        private KnowledgeWorkerProperties knowledge = new KnowledgeWorkerProperties();
        private MaintenanceWorkerProperties maintenance = new MaintenanceWorkerProperties();

        public RunWorkerProperties getRun() {
            return run;
        }

        public void setRun(RunWorkerProperties run) {
            this.run = run;
        }

        public KnowledgeWorkerProperties getKnowledge() {
            return knowledge;
        }

        public void setKnowledge(KnowledgeWorkerProperties knowledge) {
            this.knowledge = knowledge;
        }

        public MaintenanceWorkerProperties getMaintenance() {
            return maintenance;
        }

        public void setMaintenance(MaintenanceWorkerProperties maintenance) {
            this.maintenance = maintenance != null ? maintenance : new MaintenanceWorkerProperties();
        }
    }

    /**
     * 周期性数据库清理与跨存储对账 Worker 配置。
     */
    public static class MaintenanceWorkerProperties {
        private boolean enabled = true;
        private long intervalSeconds = 3600;
        private int batchSize = 50;
        private int authSessionRetentionDays = 30;
        private int idempotencyRetentionDays = 7;
        private int softDeletedSessionRetentionDays = 30;
        private int orphanEvalSessionRetentionHours = 24;
        private boolean memoryReconcileEnabled = true;
        private int memoryReconcilePageSize = 200;
        private int memoryReconcileMaxPages = 50;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalSeconds() {
            return intervalSeconds;
        }

        public void setIntervalSeconds(long intervalSeconds) {
            this.intervalSeconds = Math.max(30L, intervalSeconds);
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = Math.max(1, batchSize);
        }

        public int getAuthSessionRetentionDays() {
            return authSessionRetentionDays;
        }

        public void setAuthSessionRetentionDays(int authSessionRetentionDays) {
            this.authSessionRetentionDays = Math.max(1, authSessionRetentionDays);
        }

        public int getIdempotencyRetentionDays() {
            return idempotencyRetentionDays;
        }

        public void setIdempotencyRetentionDays(int idempotencyRetentionDays) {
            this.idempotencyRetentionDays = Math.max(1, idempotencyRetentionDays);
        }

        public int getSoftDeletedSessionRetentionDays() {
            return softDeletedSessionRetentionDays;
        }

        public void setSoftDeletedSessionRetentionDays(int softDeletedSessionRetentionDays) {
            this.softDeletedSessionRetentionDays = Math.max(1, softDeletedSessionRetentionDays);
        }

        public int getOrphanEvalSessionRetentionHours() {
            return orphanEvalSessionRetentionHours;
        }

        public void setOrphanEvalSessionRetentionHours(int orphanEvalSessionRetentionHours) {
            this.orphanEvalSessionRetentionHours = Math.max(1, orphanEvalSessionRetentionHours);
        }

        public boolean isMemoryReconcileEnabled() {
            return memoryReconcileEnabled;
        }

        public void setMemoryReconcileEnabled(boolean memoryReconcileEnabled) {
            this.memoryReconcileEnabled = memoryReconcileEnabled;
        }

        public int getMemoryReconcilePageSize() {
            return memoryReconcilePageSize;
        }

        public void setMemoryReconcilePageSize(int memoryReconcilePageSize) {
            this.memoryReconcilePageSize = Math.max(10, memoryReconcilePageSize);
        }

        public int getMemoryReconcileMaxPages() {
            return memoryReconcileMaxPages;
        }

        public void setMemoryReconcileMaxPages(int memoryReconcileMaxPages) {
            this.memoryReconcileMaxPages = Math.max(1, memoryReconcileMaxPages);
        }
    }

    public static class RunWorkerProperties {
        private boolean enabled = true;
        private int workerConcurrency = 4;
        private int leaseSeconds = 30;
        private int heartbeatSeconds = 5;
        private int executionSeconds = 300;
        private double cancelPollSeconds = 1.0;
        private double queuePollSeconds = 1.0;
        private double reclaimSeconds = 5.0;
        private double toolTimeoutSeconds = 30.0;
        private int toolConcurrency = 4;
        private double shutdownDrainSeconds = 30.0;
        private boolean contextCacheEnabled = true;
        private int contextCacheTtlSeconds = 86400;
        private int contextCacheMaxBytes = 2 * 1024 * 1024;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getWorkerConcurrency() {
            return workerConcurrency;
        }

        public void setWorkerConcurrency(int workerConcurrency) {
            this.workerConcurrency = workerConcurrency;
        }

        public int getLeaseSeconds() {
            return leaseSeconds;
        }

        public void setLeaseSeconds(int leaseSeconds) {
            this.leaseSeconds = leaseSeconds;
        }

        public int getHeartbeatSeconds() {
            return heartbeatSeconds;
        }

        public void setHeartbeatSeconds(int heartbeatSeconds) {
            this.heartbeatSeconds = heartbeatSeconds;
        }

        public int getExecutionSeconds() {
            return executionSeconds;
        }

        public void setExecutionSeconds(int executionSeconds) {
            this.executionSeconds = executionSeconds;
        }

        public double getCancelPollSeconds() {
            return cancelPollSeconds;
        }

        public void setCancelPollSeconds(double cancelPollSeconds) {
            this.cancelPollSeconds = cancelPollSeconds;
        }

        public double getQueuePollSeconds() {
            return queuePollSeconds;
        }

        public void setQueuePollSeconds(double queuePollSeconds) {
            this.queuePollSeconds = queuePollSeconds;
        }

        public double getReclaimSeconds() {
            return reclaimSeconds;
        }

        public void setReclaimSeconds(double reclaimSeconds) {
            this.reclaimSeconds = reclaimSeconds;
        }

        public double getToolTimeoutSeconds() {
            return toolTimeoutSeconds;
        }

        public void setToolTimeoutSeconds(double toolTimeoutSeconds) {
            this.toolTimeoutSeconds = toolTimeoutSeconds;
        }

        public int getToolConcurrency() {
            return toolConcurrency;
        }

        public void setToolConcurrency(int toolConcurrency) {
            this.toolConcurrency = toolConcurrency;
        }

        public double getShutdownDrainSeconds() {
            return shutdownDrainSeconds;
        }

        public void setShutdownDrainSeconds(double shutdownDrainSeconds) {
            this.shutdownDrainSeconds = shutdownDrainSeconds;
        }

        public boolean isContextCacheEnabled() {
            return contextCacheEnabled;
        }

        public void setContextCacheEnabled(boolean contextCacheEnabled) {
            this.contextCacheEnabled = contextCacheEnabled;
        }

        public int getContextCacheTtlSeconds() {
            return contextCacheTtlSeconds;
        }

        public void setContextCacheTtlSeconds(int contextCacheTtlSeconds) {
            this.contextCacheTtlSeconds = Math.max(60, contextCacheTtlSeconds);
        }

        public int getContextCacheMaxBytes() {
            return contextCacheMaxBytes;
        }

        public void setContextCacheMaxBytes(int contextCacheMaxBytes) {
            this.contextCacheMaxBytes = Math.max(1024, contextCacheMaxBytes);
        }

        /**
         * 解析取消轮询间隔，保底 50ms 避免高频率空转查询数据库。
         */
        public Duration resolveCancelPollInterval() {
            if (!Double.isFinite(cancelPollSeconds) || cancelPollSeconds <= 0.0) {
                return Duration.ofSeconds(1);
            }
            long pollMs = Math.max(50L, Math.round(cancelPollSeconds * 1000.0));
            return Duration.ofMillis(pollMs);
        }
    }

    public static class KnowledgeWorkerProperties {
        private boolean enabled = true;
        private double semanticMinScore = 0.35;
        private String ocrCacheRoot;
        private int ownerConcurrency = 2;
        private int workerConcurrency = 2;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public double getSemanticMinScore() {
            return semanticMinScore;
        }

        public void setSemanticMinScore(double semanticMinScore) {
            this.semanticMinScore = semanticMinScore;
        }

        public String getOcrCacheRoot() {
            return ocrCacheRoot;
        }

        public void setOcrCacheRoot(String ocrCacheRoot) {
            this.ocrCacheRoot = ocrCacheRoot;
        }

        public int getOwnerConcurrency() {
            return ownerConcurrency;
        }

        public void setOwnerConcurrency(int ownerConcurrency) {
            this.ownerConcurrency = ownerConcurrency;
        }

        public int getWorkerConcurrency() {
            return workerConcurrency;
        }

        public void setWorkerConcurrency(int workerConcurrency) {
            this.workerConcurrency = workerConcurrency;
        }
    }

    public static class GuardrailsProperties {
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public SecurityProperties getSecurity() {
        return security;
    }

    public HttpClientProperties getHttpClient() {
        return httpClient;
    }

    public void setHttpClient(HttpClientProperties httpClient) {
        this.httpClient = httpClient != null ? httpClient : new HttpClientProperties();
    }

    public static class HttpClientProperties {
        private int maxRequests = 128;
        private int maxRequestsPerHost = 64;
        private int maxIdleConnections = 64;
        private long keepAliveDurationMinutes = 5;
        private long connectTimeoutSeconds = 15;
        private long writeTimeoutSeconds = 30;
        private long readTimeoutSeconds = 60;
        private boolean retryOnConnectionFailure = true;

        public int getMaxRequests() {
            return maxRequests;
        }

        public void setMaxRequests(int maxRequests) {
            this.maxRequests = maxRequests;
        }

        public int getMaxRequestsPerHost() {
            return maxRequestsPerHost;
        }

        public void setMaxRequestsPerHost(int maxRequestsPerHost) {
            this.maxRequestsPerHost = maxRequestsPerHost;
        }

        public int getMaxIdleConnections() {
            return maxIdleConnections;
        }

        public void setMaxIdleConnections(int maxIdleConnections) {
            this.maxIdleConnections = maxIdleConnections;
        }

        public long getKeepAliveDurationMinutes() {
            return keepAliveDurationMinutes;
        }

        public void setKeepAliveDurationMinutes(long keepAliveDurationMinutes) {
            this.keepAliveDurationMinutes = keepAliveDurationMinutes;
        }

        public long getConnectTimeoutSeconds() {
            return connectTimeoutSeconds;
        }

        public void setConnectTimeoutSeconds(long connectTimeoutSeconds) {
            this.connectTimeoutSeconds = connectTimeoutSeconds;
        }

        public long getWriteTimeoutSeconds() {
            return writeTimeoutSeconds;
        }

        public void setWriteTimeoutSeconds(long writeTimeoutSeconds) {
            this.writeTimeoutSeconds = writeTimeoutSeconds;
        }

        public long getReadTimeoutSeconds() {
            return readTimeoutSeconds;
        }

        public void setReadTimeoutSeconds(long readTimeoutSeconds) {
            this.readTimeoutSeconds = readTimeoutSeconds;
        }

        public boolean isRetryOnConnectionFailure() {
            return retryOnConnectionFailure;
        }

        public void setRetryOnConnectionFailure(boolean retryOnConnectionFailure) {
            this.retryOnConnectionFailure = retryOnConnectionFailure;
        }
    }

    public void setSecurity(SecurityProperties security) {
        this.security = security != null ? security : new SecurityProperties();
    }

    public static class SecurityProperties {
        private Map<String, String> identityBoundParams = defaultIdentityBoundParams();
        private IdentitySpoofingPolicy identitySpoofingPolicy = IdentitySpoofingPolicy.OVERRIDE;

        private static Map<String, String> defaultIdentityBoundParams() {
            Map<String, String> map = new LinkedHashMap<>();
            map.put("operator_no", "employee_no");
            map.put("auditor_no", "employee_no");
            map.put("applicant_no", "employee_no");
            map.put("requester_no", "employee_no");
            return map;
        }

        public Map<String, String> getIdentityBoundParams() {
            return identityBoundParams;
        }

        public void setIdentityBoundParams(Map<String, String> identityBoundParams) {
            this.identityBoundParams =
                    identityBoundParams != null
                            ? new LinkedHashMap<>(identityBoundParams)
                            : new LinkedHashMap<>();
        }

        public IdentitySpoofingPolicy getIdentitySpoofingPolicy() {
            return identitySpoofingPolicy;
        }

        public void setIdentitySpoofingPolicy(IdentitySpoofingPolicy identitySpoofingPolicy) {
            this.identitySpoofingPolicy =
                    identitySpoofingPolicy != null
                            ? identitySpoofingPolicy
                            : IdentitySpoofingPolicy.OVERRIDE;
        }
    }

    public RunStreamProperties getRunStream() {
        return runStream;
    }

    public void setRunStream(RunStreamProperties runStream) {
        this.runStream = runStream != null ? runStream : new RunStreamProperties();
    }

    public static class RunStreamProperties {
        private int terminalRetentionHours = 24;
        private long reconcileIntervalMs = 10_000L;
        private long heartbeatIntervalMs = 10_000L;
        private long readBlockMs = 1_000L;
        private int readCount = 100;
        private long maxPayloadBytesPerRun = 16L * 1024L * 1024L;
        private long maxBatchBytes = 1024L * 1024L;
        private int epochRetentionDays = 7;

        public int getTerminalRetentionHours() {
            return terminalRetentionHours;
        }

        public void setTerminalRetentionHours(int terminalRetentionHours) {
            this.terminalRetentionHours = terminalRetentionHours;
        }

        public long getReconcileIntervalMs() {
            return reconcileIntervalMs;
        }

        public void setReconcileIntervalMs(long reconcileIntervalMs) {
            this.reconcileIntervalMs = reconcileIntervalMs;
        }

        public long getHeartbeatIntervalMs() {
            return heartbeatIntervalMs;
        }

        public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = heartbeatIntervalMs;
        }

        public long getReadBlockMs() {
            return readBlockMs;
        }

        public void setReadBlockMs(long readBlockMs) {
            this.readBlockMs = readBlockMs;
        }

        public int getReadCount() {
            return readCount;
        }

        public void setReadCount(int readCount) {
            this.readCount = readCount;
        }

        public long getMaxPayloadBytesPerRun() {
            return maxPayloadBytesPerRun;
        }

        public void setMaxPayloadBytesPerRun(long maxPayloadBytesPerRun) {
            this.maxPayloadBytesPerRun = maxPayloadBytesPerRun;
        }

        public long getMaxBatchBytes() {
            return maxBatchBytes;
        }

        public void setMaxBatchBytes(long maxBatchBytes) {
            this.maxBatchBytes = maxBatchBytes;
        }

        public int getEpochRetentionDays() {
            return epochRetentionDays;
        }

        public void setEpochRetentionDays(int epochRetentionDays) {
            this.epochRetentionDays = epochRetentionDays;
        }
    }

    public EvalProperties getEval() {
        return eval;
    }

    public void setEval(EvalProperties eval) {
        this.eval = eval;
    }

    public static class EvalProperties {
        private boolean enabled = true;
        private int maxConcurrency = 4;
        private int gradingMaxConcurrency = 4;
        private long pollIntervalMs = 1500;
        private int defaultTrialTimeoutSeconds = 120;
        private int defaultGradingTimeoutSeconds = 120;
        private BigDecimal inputCostPer1mTokensUsd = BigDecimal.ZERO;
        private BigDecimal outputCostPer1mTokensUsd = BigDecimal.ZERO;
        private EvalToolExecutionMode defaultToolExecutionMode = EvalToolExecutionMode.MOCK_EXTERNAL;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxConcurrency() {
            return maxConcurrency;
        }

        public void setMaxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
        }

        public int getGradingMaxConcurrency() {
            return gradingMaxConcurrency;
        }

        public void setGradingMaxConcurrency(int gradingMaxConcurrency) {
            this.gradingMaxConcurrency = gradingMaxConcurrency;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getDefaultTrialTimeoutSeconds() {
            return defaultTrialTimeoutSeconds;
        }

        public void setDefaultTrialTimeoutSeconds(int defaultTrialTimeoutSeconds) {
            this.defaultTrialTimeoutSeconds = defaultTrialTimeoutSeconds;
        }

        public int getDefaultGradingTimeoutSeconds() {
            return defaultGradingTimeoutSeconds;
        }

        public void setDefaultGradingTimeoutSeconds(int defaultGradingTimeoutSeconds) {
            this.defaultGradingTimeoutSeconds = defaultGradingTimeoutSeconds;
        }

        public BigDecimal getInputCostPer1mTokensUsd() {
            return inputCostPer1mTokensUsd;
        }

        public void setInputCostPer1mTokensUsd(BigDecimal inputCostPer1mTokensUsd) {
            this.inputCostPer1mTokensUsd = inputCostPer1mTokensUsd;
        }

        public BigDecimal getOutputCostPer1mTokensUsd() {
            return outputCostPer1mTokensUsd;
        }

        public void setOutputCostPer1mTokensUsd(BigDecimal outputCostPer1mTokensUsd) {
            this.outputCostPer1mTokensUsd = outputCostPer1mTokensUsd;
        }

        public EvalToolExecutionMode getDefaultToolExecutionMode() {
            return defaultToolExecutionMode;
        }

        public void setDefaultToolExecutionMode(EvalToolExecutionMode defaultToolExecutionMode) {
            this.defaultToolExecutionMode = defaultToolExecutionMode != null
                    ? defaultToolExecutionMode
                    : EvalToolExecutionMode.MOCK_EXTERNAL;
        }
    }

    public ToolProperties getTool() {
        return tool;
    }

    public void setTool(ToolProperties tool) {
        this.tool = tool;
    }

    public static class ToolProperties {
        private RetryProperties retry = new RetryProperties();

        public RetryProperties getRetry() {
            return retry;
        }

        public void setRetry(RetryProperties retry) {
            this.retry = retry;
        }
    }

    public static class RetryProperties {
        private int maxRetries = 2;
        private long initialBackoffMs = 300;
        private long maxBackoffMs = 2000;
        private long totalTimeoutMs = 30000;
        private int sameArgsCircuitLimit = 2;
        private int sameToolCircuitLimit = 3;

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        public long getInitialBackoffMs() {
            return initialBackoffMs;
        }

        public void setInitialBackoffMs(long initialBackoffMs) {
            this.initialBackoffMs = initialBackoffMs;
        }

        public long getMaxBackoffMs() {
            return maxBackoffMs;
        }

        public void setMaxBackoffMs(long maxBackoffMs) {
            this.maxBackoffMs = maxBackoffMs;
        }

        public long getTotalTimeoutMs() {
            return totalTimeoutMs;
        }

        public void setTotalTimeoutMs(long totalTimeoutMs) {
            this.totalTimeoutMs = totalTimeoutMs;
        }

        public int getSameArgsCircuitLimit() {
            return sameArgsCircuitLimit;
        }

        public void setSameArgsCircuitLimit(int sameArgsCircuitLimit) {
            this.sameArgsCircuitLimit = sameArgsCircuitLimit;
        }

        public int getSameToolCircuitLimit() {
            return sameToolCircuitLimit;
        }

        public void setSameToolCircuitLimit(int sameToolCircuitLimit) {
            this.sameToolCircuitLimit = sameToolCircuitLimit;
        }
    }
}
