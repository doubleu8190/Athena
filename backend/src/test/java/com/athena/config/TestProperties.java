package com.athena.config;

import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.common.enums.SandboxMode;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.HttpClientProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.MaintenanceWorkerProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.RetryProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.config.properties.WorkersProperties;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试代码专用的不可变 *Properties record 构造辅助工厂。 */
public final class TestProperties {

    private TestProperties() {}

    public static EmbeddingBuilder embedding() {
        return new EmbeddingBuilder(EmbeddingProperties.defaults());
    }

    public static EmbeddingBuilder embedding(EmbeddingProperties base) {
        return new EmbeddingBuilder(base != null ? base : EmbeddingProperties.defaults());
    }

    public static EvalBuilder eval() {
        return new EvalBuilder(EvalProperties.defaults());
    }

    public static EvalBuilder eval(EvalProperties base) {
        return new EvalBuilder(base != null ? base : EvalProperties.defaults());
    }

    public static GuardrailsBuilder guardrails() {
        return new GuardrailsBuilder(GuardrailsProperties.defaults());
    }

    public static GuardrailsBuilder guardrails(GuardrailsProperties base) {
        return new GuardrailsBuilder(base != null ? base : GuardrailsProperties.defaults());
    }

    public static HttpClientBuilder httpClient() {
        return new HttpClientBuilder(HttpClientProperties.defaults());
    }

    public static HttpClientBuilder httpClient(HttpClientProperties base) {
        return new HttpClientBuilder(base != null ? base : HttpClientProperties.defaults());
    }

    public static KnowledgeWorkerBuilder knowledgeWorker() {
        return new KnowledgeWorkerBuilder(KnowledgeWorkerProperties.defaults());
    }

    public static KnowledgeWorkerBuilder knowledgeWorker(KnowledgeWorkerProperties base) {
        return new KnowledgeWorkerBuilder(
                base != null ? base : KnowledgeWorkerProperties.defaults());
    }

    public static LlmBuilder llm() {
        return new LlmBuilder(LlmProperties.defaults());
    }

    public static LlmBuilder llm(LlmProperties base) {
        return new LlmBuilder(base != null ? base : LlmProperties.defaults());
    }

    public static MaintenanceWorkerBuilder maintenanceWorker() {
        return new MaintenanceWorkerBuilder(MaintenanceWorkerProperties.defaults());
    }

    public static MaintenanceWorkerBuilder maintenanceWorker(MaintenanceWorkerProperties base) {
        return new MaintenanceWorkerBuilder(
                base != null ? base : MaintenanceWorkerProperties.defaults());
    }

    public static McpBuilder mcp() {
        return new McpBuilder(McpProperties.defaults());
    }

    public static McpBuilder mcp(McpProperties base) {
        return new McpBuilder(base != null ? base : McpProperties.defaults());
    }

    public static OcrBuilder ocr() {
        return new OcrBuilder(OcrProperties.defaults());
    }

    public static OcrBuilder ocr(OcrProperties base) {
        return new OcrBuilder(base != null ? base : OcrProperties.defaults());
    }

    public static QdrantBuilder qdrant() {
        return new QdrantBuilder(QdrantProperties.defaults());
    }

    public static QdrantBuilder qdrant(QdrantProperties base) {
        return new QdrantBuilder(base != null ? base : QdrantProperties.defaults());
    }

    public static RedisBuilder redis() {
        return new RedisBuilder(RedisProperties.defaults());
    }

    public static RedisBuilder redis(RedisProperties base) {
        return new RedisBuilder(base != null ? base : RedisProperties.defaults());
    }

    public static RerankBuilder rerank() {
        return new RerankBuilder(RerankProperties.defaults());
    }

    public static RerankBuilder rerank(RerankProperties base) {
        return new RerankBuilder(base != null ? base : RerankProperties.defaults());
    }

    public static RetryBuilder retry() {
        return new RetryBuilder(RetryProperties.defaults());
    }

    public static RetryBuilder retry(RetryProperties base) {
        return new RetryBuilder(base != null ? base : RetryProperties.defaults());
    }

    public static RunStreamBuilder runStream() {
        return new RunStreamBuilder(RunStreamProperties.defaults());
    }

    public static RunStreamBuilder runStream(RunStreamProperties base) {
        return new RunStreamBuilder(base != null ? base : RunStreamProperties.defaults());
    }

    public static RunWorkerBuilder runWorker() {
        return new RunWorkerBuilder(RunWorkerProperties.defaults());
    }

    public static RunWorkerBuilder runWorker(RunWorkerProperties base) {
        return new RunWorkerBuilder(base != null ? base : RunWorkerProperties.defaults());
    }

    public static SandboxBuilder sandbox() {
        return new SandboxBuilder(SandboxProperties.defaults());
    }

    public static SandboxBuilder sandbox(SandboxProperties base) {
        return new SandboxBuilder(base != null ? base : SandboxProperties.defaults());
    }

    public static SecurityBuilder security() {
        return new SecurityBuilder(SecurityProperties.defaults());
    }

    public static SecurityBuilder security(SecurityProperties base) {
        return new SecurityBuilder(base != null ? base : SecurityProperties.defaults());
    }

    public static SkillBuilder skill() {
        return new SkillBuilder(SkillProperties.defaults());
    }

    public static SkillBuilder skill(SkillProperties base) {
        return new SkillBuilder(base != null ? base : SkillProperties.defaults());
    }

    public static StorageBuilder storage() {
        return new StorageBuilder(StorageProperties.defaults());
    }

    public static StorageBuilder storage(StorageProperties base) {
        return new StorageBuilder(base != null ? base : StorageProperties.defaults());
    }

    public static ToolBuilder tool() {
        return new ToolBuilder(ToolProperties.defaults());
    }

    public static ToolBuilder tool(ToolProperties base) {
        return new ToolBuilder(base != null ? base : ToolProperties.defaults());
    }

    public static WorkersBuilder workers() {
        return new WorkersBuilder(WorkersProperties.defaults());
    }

    public static WorkersBuilder workers(WorkersProperties base) {
        return new WorkersBuilder(base != null ? base : WorkersProperties.defaults());
    }

    public static final class EmbeddingBuilder {
        private String baseUrl;
        private String apiKey;
        private String model;
        private int dimensions;
        private boolean sendDimensions;
        private double timeoutSeconds;
        private int batchSize;

        private EmbeddingBuilder(EmbeddingProperties base) {
            this.baseUrl = base.baseUrl();
            this.apiKey = base.apiKey();
            this.model = base.model();
            this.dimensions = base.dimensions();
            this.sendDimensions = base.sendDimensions();
            this.timeoutSeconds = base.timeoutSeconds();
            this.batchSize = base.batchSize();
        }

        public EmbeddingBuilder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public EmbeddingBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public EmbeddingBuilder model(String model) {
            this.model = model;
            return this;
        }

        public EmbeddingBuilder dimensions(int dimensions) {
            this.dimensions = dimensions;
            return this;
        }

        public EmbeddingBuilder sendDimensions(boolean sendDimensions) {
            this.sendDimensions = sendDimensions;
            return this;
        }

        public EmbeddingBuilder timeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public EmbeddingBuilder batchSize(int batchSize) {
            this.batchSize = batchSize;
            return this;
        }

        public EmbeddingProperties build() {
            return new EmbeddingProperties(
                    baseUrl, apiKey, model, dimensions, sendDimensions, timeoutSeconds, batchSize);
        }
    }

    public static final class EvalBuilder {
        private boolean enabled;
        private int maxConcurrency;
        private int gradingMaxConcurrency;
        private long pollIntervalMs;
        private long reclaimIntervalMs;
        private int defaultTrialTimeoutSeconds;
        private int defaultGradingTimeoutSeconds;
        private BigDecimal inputCostPer1mTokensUsd;
        private BigDecimal outputCostPer1mTokensUsd;
        private EvalToolExecutionMode defaultToolExecutionMode;
        private int trialLeaseSeconds;
        private long leaseRenewIntervalMs;

        private EvalBuilder(EvalProperties base) {
            this.enabled = base.enabled();
            this.maxConcurrency = base.maxConcurrency();
            this.gradingMaxConcurrency = base.gradingMaxConcurrency();
            this.pollIntervalMs = base.pollIntervalMs();
            this.reclaimIntervalMs = base.reclaimIntervalMs();
            this.defaultTrialTimeoutSeconds = base.defaultTrialTimeoutSeconds();
            this.defaultGradingTimeoutSeconds = base.defaultGradingTimeoutSeconds();
            this.inputCostPer1mTokensUsd = base.inputCostPer1mTokensUsd();
            this.outputCostPer1mTokensUsd = base.outputCostPer1mTokensUsd();
            this.defaultToolExecutionMode = base.defaultToolExecutionMode();
            this.trialLeaseSeconds = base.trialLeaseSeconds();
            this.leaseRenewIntervalMs = base.leaseRenewIntervalMs();
        }

        public EvalBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public EvalBuilder maxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public EvalBuilder gradingMaxConcurrency(int gradingMaxConcurrency) {
            this.gradingMaxConcurrency = gradingMaxConcurrency;
            return this;
        }

        public EvalBuilder pollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
            return this;
        }

        public EvalBuilder reclaimIntervalMs(long reclaimIntervalMs) {
            this.reclaimIntervalMs = reclaimIntervalMs;
            return this;
        }

        public EvalBuilder defaultTrialTimeoutSeconds(int defaultTrialTimeoutSeconds) {
            this.defaultTrialTimeoutSeconds = defaultTrialTimeoutSeconds;
            return this;
        }

        public EvalBuilder defaultGradingTimeoutSeconds(int defaultGradingTimeoutSeconds) {
            this.defaultGradingTimeoutSeconds = defaultGradingTimeoutSeconds;
            return this;
        }

        public EvalBuilder inputCostPer1mTokensUsd(BigDecimal inputCostPer1mTokensUsd) {
            this.inputCostPer1mTokensUsd = inputCostPer1mTokensUsd;
            return this;
        }

        public EvalBuilder outputCostPer1mTokensUsd(BigDecimal outputCostPer1mTokensUsd) {
            this.outputCostPer1mTokensUsd = outputCostPer1mTokensUsd;
            return this;
        }

        public EvalBuilder defaultToolExecutionMode(
                EvalToolExecutionMode defaultToolExecutionMode) {
            this.defaultToolExecutionMode = defaultToolExecutionMode;
            return this;
        }

        public EvalBuilder trialLeaseSeconds(int trialLeaseSeconds) {
            this.trialLeaseSeconds = trialLeaseSeconds;
            return this;
        }

        public EvalBuilder leaseRenewIntervalMs(long leaseRenewIntervalMs) {
            this.leaseRenewIntervalMs = leaseRenewIntervalMs;
            return this;
        }

        public EvalProperties build() {
            return new EvalProperties(
                    enabled,
                    maxConcurrency,
                    gradingMaxConcurrency,
                    pollIntervalMs,
                    reclaimIntervalMs,
                    defaultTrialTimeoutSeconds,
                    defaultGradingTimeoutSeconds,
                    inputCostPer1mTokensUsd,
                    outputCostPer1mTokensUsd,
                    defaultToolExecutionMode,
                    trialLeaseSeconds,
                    leaseRenewIntervalMs);
        }
    }

    public static final class GuardrailsBuilder {
        private boolean enabled;

        private GuardrailsBuilder(GuardrailsProperties base) {
            this.enabled = base.enabled();
        }

        public GuardrailsBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public GuardrailsProperties build() {
            return new GuardrailsProperties(enabled);
        }
    }

    public static final class HttpClientBuilder {
        private int maxRequests;
        private int maxRequestsPerHost;
        private int maxIdleConnections;
        private long keepAliveDurationMinutes;
        private long connectTimeoutSeconds;
        private long writeTimeoutSeconds;
        private long readTimeoutSeconds;
        private boolean retryOnConnectionFailure;

        private HttpClientBuilder(HttpClientProperties base) {
            this.maxRequests = base.maxRequests();
            this.maxRequestsPerHost = base.maxRequestsPerHost();
            this.maxIdleConnections = base.maxIdleConnections();
            this.keepAliveDurationMinutes = base.keepAliveDurationMinutes();
            this.connectTimeoutSeconds = base.connectTimeoutSeconds();
            this.writeTimeoutSeconds = base.writeTimeoutSeconds();
            this.readTimeoutSeconds = base.readTimeoutSeconds();
            this.retryOnConnectionFailure = base.retryOnConnectionFailure();
        }

        public HttpClientBuilder maxRequests(int maxRequests) {
            this.maxRequests = maxRequests;
            return this;
        }

        public HttpClientBuilder maxRequestsPerHost(int maxRequestsPerHost) {
            this.maxRequestsPerHost = maxRequestsPerHost;
            return this;
        }

        public HttpClientBuilder maxIdleConnections(int maxIdleConnections) {
            this.maxIdleConnections = maxIdleConnections;
            return this;
        }

        public HttpClientBuilder keepAliveDurationMinutes(long keepAliveDurationMinutes) {
            this.keepAliveDurationMinutes = keepAliveDurationMinutes;
            return this;
        }

        public HttpClientBuilder connectTimeoutSeconds(long connectTimeoutSeconds) {
            this.connectTimeoutSeconds = connectTimeoutSeconds;
            return this;
        }

        public HttpClientBuilder writeTimeoutSeconds(long writeTimeoutSeconds) {
            this.writeTimeoutSeconds = writeTimeoutSeconds;
            return this;
        }

        public HttpClientBuilder readTimeoutSeconds(long readTimeoutSeconds) {
            this.readTimeoutSeconds = readTimeoutSeconds;
            return this;
        }

        public HttpClientBuilder retryOnConnectionFailure(boolean retryOnConnectionFailure) {
            this.retryOnConnectionFailure = retryOnConnectionFailure;
            return this;
        }

        public HttpClientProperties build() {
            return new HttpClientProperties(
                    maxRequests,
                    maxRequestsPerHost,
                    maxIdleConnections,
                    keepAliveDurationMinutes,
                    connectTimeoutSeconds,
                    writeTimeoutSeconds,
                    readTimeoutSeconds,
                    retryOnConnectionFailure);
        }
    }

    public static final class KnowledgeWorkerBuilder {
        private boolean enabled;
        private double semanticMinScore;
        private int defaultContextBudget;
        private String ocrCacheRoot;
        private int ownerConcurrency;
        private int workerConcurrency;

        private KnowledgeWorkerBuilder(KnowledgeWorkerProperties base) {
            this.enabled = base.enabled();
            this.semanticMinScore = base.semanticMinScore();
            this.defaultContextBudget = base.defaultContextBudget();
            this.ocrCacheRoot = base.ocrCacheRoot();
            this.ownerConcurrency = base.ownerConcurrency();
            this.workerConcurrency = base.workerConcurrency();
        }

        public KnowledgeWorkerBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public KnowledgeWorkerBuilder semanticMinScore(double semanticMinScore) {
            this.semanticMinScore = semanticMinScore;
            return this;
        }

        public KnowledgeWorkerBuilder defaultContextBudget(int defaultContextBudget) {
            this.defaultContextBudget = defaultContextBudget;
            return this;
        }

        public KnowledgeWorkerBuilder ocrCacheRoot(String ocrCacheRoot) {
            this.ocrCacheRoot = ocrCacheRoot;
            return this;
        }

        public KnowledgeWorkerBuilder ownerConcurrency(int ownerConcurrency) {
            this.ownerConcurrency = ownerConcurrency;
            return this;
        }

        public KnowledgeWorkerBuilder workerConcurrency(int workerConcurrency) {
            this.workerConcurrency = workerConcurrency;
            return this;
        }

        public KnowledgeWorkerProperties build() {
            return new KnowledgeWorkerProperties(
                    enabled,
                    semanticMinScore,
                    defaultContextBudget,
                    ocrCacheRoot,
                    ownerConcurrency,
                    workerConcurrency);
        }
    }

    public static final class LlmBuilder {
        private long defaultTriggerTokens;
        private double defaultTriggerRatio;
        private double defaultTargetRatio;
        private double defaultRecentRatio;
        private long defaultRecentTokenCap;
        private double defaultSummaryRatio;
        private long defaultSummaryTokenCap;
        private long cancelPollIntervalMillis;
        private int compressionChunkMaxInputTokens;
        private int episodeFoldBatchSize;
        private int maxToolResultContextChars;
        private boolean piiMaskingEnabled;
        private int maxConcurrentPerModel;
        private int maxConcurrentBackground;
        private long rateLimitAcquireTimeoutMillis;
        private int maxRpmPerModel;
        private long rateLimitLeaseMillis;
        private long rateLimitRenewIntervalMillis;
        private boolean promptCacheKeyEnabled;
        private boolean allowPrivateEndpoints;
        private List<String> allowedPrivateHosts;
        private List<String> toolClearingExcludeTools;

        private LlmBuilder(LlmProperties base) {
            this.defaultTriggerTokens = base.defaultTriggerTokens();
            this.defaultTriggerRatio = base.defaultTriggerRatio();
            this.defaultTargetRatio = base.defaultTargetRatio();
            this.defaultRecentRatio = base.defaultRecentRatio();
            this.defaultRecentTokenCap = base.defaultRecentTokenCap();
            this.defaultSummaryRatio = base.defaultSummaryRatio();
            this.defaultSummaryTokenCap = base.defaultSummaryTokenCap();
            this.cancelPollIntervalMillis = base.cancelPollIntervalMillis();
            this.compressionChunkMaxInputTokens = base.compressionChunkMaxInputTokens();
            this.episodeFoldBatchSize = base.episodeFoldBatchSize();
            this.maxToolResultContextChars = base.maxToolResultContextChars();
            this.piiMaskingEnabled = base.piiMaskingEnabled();
            this.maxConcurrentPerModel = base.maxConcurrentPerModel();
            this.maxConcurrentBackground = base.maxConcurrentBackground();
            this.rateLimitAcquireTimeoutMillis = base.rateLimitAcquireTimeoutMillis();
            this.maxRpmPerModel = base.maxRpmPerModel();
            this.rateLimitLeaseMillis = base.rateLimitLeaseMillis();
            this.rateLimitRenewIntervalMillis = base.rateLimitRenewIntervalMillis();
            this.promptCacheKeyEnabled = base.promptCacheKeyEnabled();
            this.allowPrivateEndpoints = base.allowPrivateEndpoints();
            this.allowedPrivateHosts = base.allowedPrivateHosts();
            this.toolClearingExcludeTools = base.toolClearingExcludeTools();
        }

        public LlmBuilder defaultTriggerTokens(long defaultTriggerTokens) {
            this.defaultTriggerTokens = defaultTriggerTokens;
            return this;
        }

        public LlmBuilder defaultTriggerRatio(double defaultTriggerRatio) {
            this.defaultTriggerRatio = defaultTriggerRatio;
            return this;
        }

        public LlmBuilder defaultTargetRatio(double defaultTargetRatio) {
            this.defaultTargetRatio = defaultTargetRatio;
            return this;
        }

        public LlmBuilder defaultRecentRatio(double defaultRecentRatio) {
            this.defaultRecentRatio = defaultRecentRatio;
            return this;
        }

        public LlmBuilder defaultRecentTokenCap(long defaultRecentTokenCap) {
            this.defaultRecentTokenCap = defaultRecentTokenCap;
            return this;
        }

        public LlmBuilder defaultSummaryRatio(double defaultSummaryRatio) {
            this.defaultSummaryRatio = defaultSummaryRatio;
            return this;
        }

        public LlmBuilder defaultSummaryTokenCap(long defaultSummaryTokenCap) {
            this.defaultSummaryTokenCap = defaultSummaryTokenCap;
            return this;
        }

        public LlmBuilder cancelPollIntervalMillis(long cancelPollIntervalMillis) {
            this.cancelPollIntervalMillis = cancelPollIntervalMillis;
            return this;
        }

        public LlmBuilder compressionChunkMaxInputTokens(int compressionChunkMaxInputTokens) {
            this.compressionChunkMaxInputTokens = compressionChunkMaxInputTokens;
            return this;
        }

        public LlmBuilder episodeFoldBatchSize(int episodeFoldBatchSize) {
            this.episodeFoldBatchSize = episodeFoldBatchSize;
            return this;
        }

        public LlmBuilder maxToolResultContextChars(int maxToolResultContextChars) {
            this.maxToolResultContextChars = maxToolResultContextChars;
            return this;
        }

        public LlmBuilder piiMaskingEnabled(boolean piiMaskingEnabled) {
            this.piiMaskingEnabled = piiMaskingEnabled;
            return this;
        }

        public LlmBuilder maxConcurrentPerModel(int maxConcurrentPerModel) {
            this.maxConcurrentPerModel = maxConcurrentPerModel;
            return this;
        }

        public LlmBuilder maxConcurrentBackground(int maxConcurrentBackground) {
            this.maxConcurrentBackground = maxConcurrentBackground;
            return this;
        }

        public LlmBuilder rateLimitAcquireTimeoutMillis(long rateLimitAcquireTimeoutMillis) {
            this.rateLimitAcquireTimeoutMillis = rateLimitAcquireTimeoutMillis;
            return this;
        }

        public LlmBuilder maxRpmPerModel(int maxRpmPerModel) {
            this.maxRpmPerModel = maxRpmPerModel;
            return this;
        }

        public LlmBuilder rateLimitLeaseMillis(long rateLimitLeaseMillis) {
            this.rateLimitLeaseMillis = rateLimitLeaseMillis;
            return this;
        }

        public LlmBuilder rateLimitRenewIntervalMillis(long rateLimitRenewIntervalMillis) {
            this.rateLimitRenewIntervalMillis = rateLimitRenewIntervalMillis;
            return this;
        }

        public LlmBuilder promptCacheKeyEnabled(boolean promptCacheKeyEnabled) {
            this.promptCacheKeyEnabled = promptCacheKeyEnabled;
            return this;
        }

        public LlmBuilder allowPrivateEndpoints(boolean allowPrivateEndpoints) {
            this.allowPrivateEndpoints = allowPrivateEndpoints;
            return this;
        }

        public LlmBuilder allowedPrivateHosts(List<String> allowedPrivateHosts) {
            this.allowedPrivateHosts = allowedPrivateHosts;
            return this;
        }

        public LlmBuilder toolClearingExcludeTools(List<String> toolClearingExcludeTools) {
            this.toolClearingExcludeTools = toolClearingExcludeTools;
            return this;
        }

        public LlmProperties build() {
            return new LlmProperties(
                    defaultTriggerTokens,
                    defaultTriggerRatio,
                    defaultTargetRatio,
                    defaultRecentRatio,
                    defaultRecentTokenCap,
                    defaultSummaryRatio,
                    defaultSummaryTokenCap,
                    cancelPollIntervalMillis,
                    compressionChunkMaxInputTokens,
                    episodeFoldBatchSize,
                    maxToolResultContextChars,
                    piiMaskingEnabled,
                    maxConcurrentPerModel,
                    maxConcurrentBackground,
                    rateLimitAcquireTimeoutMillis,
                    maxRpmPerModel,
                    rateLimitLeaseMillis,
                    rateLimitRenewIntervalMillis,
                    promptCacheKeyEnabled,
                    allowPrivateEndpoints,
                    allowedPrivateHosts,
                    toolClearingExcludeTools);
        }
    }

    public static final class MaintenanceWorkerBuilder {
        private boolean enabled;
        private long initialDelaySeconds;
        private long intervalSeconds;
        private int batchSize;
        private int authSessionRetentionDays;
        private int idempotencyRetentionDays;
        private int softDeletedSessionRetentionDays;
        private int orphanEvalSessionRetentionHours;
        private boolean memoryReconcileEnabled;
        private int memoryReconcilePageSize;
        private int memoryReconcileMaxPages;

        private MaintenanceWorkerBuilder(MaintenanceWorkerProperties base) {
            this.enabled = base.enabled();
            this.initialDelaySeconds = base.initialDelaySeconds();
            this.intervalSeconds = base.intervalSeconds();
            this.batchSize = base.batchSize();
            this.authSessionRetentionDays = base.authSessionRetentionDays();
            this.idempotencyRetentionDays = base.idempotencyRetentionDays();
            this.softDeletedSessionRetentionDays = base.softDeletedSessionRetentionDays();
            this.orphanEvalSessionRetentionHours = base.orphanEvalSessionRetentionHours();
            this.memoryReconcileEnabled = base.memoryReconcileEnabled();
            this.memoryReconcilePageSize = base.memoryReconcilePageSize();
            this.memoryReconcileMaxPages = base.memoryReconcileMaxPages();
        }

        public MaintenanceWorkerBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public MaintenanceWorkerBuilder initialDelaySeconds(long initialDelaySeconds) {
            this.initialDelaySeconds = initialDelaySeconds;
            return this;
        }

        public MaintenanceWorkerBuilder intervalSeconds(long intervalSeconds) {
            this.intervalSeconds = intervalSeconds;
            return this;
        }

        public MaintenanceWorkerBuilder batchSize(int batchSize) {
            this.batchSize = batchSize;
            return this;
        }

        public MaintenanceWorkerBuilder authSessionRetentionDays(int authSessionRetentionDays) {
            this.authSessionRetentionDays = authSessionRetentionDays;
            return this;
        }

        public MaintenanceWorkerBuilder idempotencyRetentionDays(int idempotencyRetentionDays) {
            this.idempotencyRetentionDays = idempotencyRetentionDays;
            return this;
        }

        public MaintenanceWorkerBuilder softDeletedSessionRetentionDays(
                int softDeletedSessionRetentionDays) {
            this.softDeletedSessionRetentionDays = softDeletedSessionRetentionDays;
            return this;
        }

        public MaintenanceWorkerBuilder orphanEvalSessionRetentionHours(
                int orphanEvalSessionRetentionHours) {
            this.orphanEvalSessionRetentionHours = orphanEvalSessionRetentionHours;
            return this;
        }

        public MaintenanceWorkerBuilder memoryReconcileEnabled(boolean memoryReconcileEnabled) {
            this.memoryReconcileEnabled = memoryReconcileEnabled;
            return this;
        }

        public MaintenanceWorkerBuilder memoryReconcilePageSize(int memoryReconcilePageSize) {
            this.memoryReconcilePageSize = memoryReconcilePageSize;
            return this;
        }

        public MaintenanceWorkerBuilder memoryReconcileMaxPages(int memoryReconcileMaxPages) {
            this.memoryReconcileMaxPages = memoryReconcileMaxPages;
            return this;
        }

        public MaintenanceWorkerProperties build() {
            return new MaintenanceWorkerProperties(
                    enabled,
                    initialDelaySeconds,
                    intervalSeconds,
                    batchSize,
                    authSessionRetentionDays,
                    idempotencyRetentionDays,
                    softDeletedSessionRetentionDays,
                    orphanEvalSessionRetentionHours,
                    memoryReconcileEnabled,
                    memoryReconcilePageSize,
                    memoryReconcileMaxPages);
        }
    }

    public static final class McpBuilder {
        private String secretKey;
        private int secretKeyVersion;
        private String stdioBaseEnvNames;
        private int deadlineSeconds;
        private int maxResponseBytes;

        private McpBuilder(McpProperties base) {
            this.secretKey = base.secretKey();
            this.secretKeyVersion = base.secretKeyVersion();
            this.stdioBaseEnvNames = base.stdioBaseEnvNames();
            this.deadlineSeconds = base.deadlineSeconds();
            this.maxResponseBytes = base.maxResponseBytes();
        }

        public McpBuilder secretKey(String secretKey) {
            this.secretKey = secretKey;
            return this;
        }

        public McpBuilder secretKeyVersion(int secretKeyVersion) {
            this.secretKeyVersion = secretKeyVersion;
            return this;
        }

        public McpBuilder stdioBaseEnvNames(String stdioBaseEnvNames) {
            this.stdioBaseEnvNames = stdioBaseEnvNames;
            return this;
        }

        public McpBuilder deadlineSeconds(int deadlineSeconds) {
            this.deadlineSeconds = deadlineSeconds;
            return this;
        }

        public McpBuilder maxResponseBytes(int maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
            return this;
        }

        public McpProperties build() {
            return new McpProperties(
                    secretKey,
                    secretKeyVersion,
                    stdioBaseEnvNames,
                    deadlineSeconds,
                    maxResponseBytes);
        }
    }

    public static final class OcrBuilder {
        private String baseUrl;
        private String apiKey;
        private double timeoutSeconds;
        private int maxPagesPerBatch;
        private int minTextChars;

        private OcrBuilder(OcrProperties base) {
            this.baseUrl = base.baseUrl();
            this.apiKey = base.apiKey();
            this.timeoutSeconds = base.timeoutSeconds();
            this.maxPagesPerBatch = base.maxPagesPerBatch();
            this.minTextChars = base.minTextChars();
        }

        public OcrBuilder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public OcrBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public OcrBuilder timeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public OcrBuilder maxPagesPerBatch(int maxPagesPerBatch) {
            this.maxPagesPerBatch = maxPagesPerBatch;
            return this;
        }

        public OcrBuilder minTextChars(int minTextChars) {
            this.minTextChars = minTextChars;
            return this;
        }

        public OcrProperties build() {
            return new OcrProperties(
                    baseUrl, apiKey, timeoutSeconds, maxPagesPerBatch, minTextChars);
        }
    }

    public static final class QdrantBuilder {
        private String url;
        private String apiKey;
        private String collection;
        private String memoryCollection;
        private String graphStoreCollection;
        private int timeoutSeconds;

        private QdrantBuilder(QdrantProperties base) {
            this.url = base.url();
            this.apiKey = base.apiKey();
            this.collection = base.collection();
            this.memoryCollection = base.memoryCollection();
            this.graphStoreCollection = base.graphStoreCollection();
            this.timeoutSeconds = base.timeoutSeconds();
        }

        public QdrantBuilder url(String url) {
            this.url = url;
            return this;
        }

        public QdrantBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public QdrantBuilder collection(String collection) {
            this.collection = collection;
            return this;
        }

        public QdrantBuilder memoryCollection(String memoryCollection) {
            this.memoryCollection = memoryCollection;
            return this;
        }

        public QdrantBuilder graphStoreCollection(String graphStoreCollection) {
            this.graphStoreCollection = graphStoreCollection;
            return this;
        }

        public QdrantBuilder timeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public QdrantProperties build() {
            return new QdrantProperties(
                    url,
                    apiKey,
                    collection,
                    memoryCollection,
                    graphStoreCollection,
                    timeoutSeconds);
        }
    }

    public static final class RedisBuilder {
        private String url;

        private RedisBuilder(RedisProperties base) {
            this.url = base.url();
        }

        public RedisBuilder url(String url) {
            this.url = url;
            return this;
        }

        public RedisProperties build() {
            return new RedisProperties(url);
        }
    }

    public static final class RerankBuilder {
        private String baseUrl;
        private String apiKey;
        private String model;
        private int candidateLimit;
        private Double minScore;
        private double timeoutSeconds;
        private int maxRetries;

        private RerankBuilder(RerankProperties base) {
            this.baseUrl = base.baseUrl();
            this.apiKey = base.apiKey();
            this.model = base.model();
            this.candidateLimit = base.candidateLimit();
            this.minScore = base.minScore();
            this.timeoutSeconds = base.timeoutSeconds();
            this.maxRetries = base.maxRetries();
        }

        public RerankBuilder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public RerankBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public RerankBuilder model(String model) {
            this.model = model;
            return this;
        }

        public RerankBuilder candidateLimit(int candidateLimit) {
            this.candidateLimit = candidateLimit;
            return this;
        }

        public RerankBuilder minScore(Double minScore) {
            this.minScore = minScore;
            return this;
        }

        public RerankBuilder timeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public RerankBuilder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public RerankProperties build() {
            return new RerankProperties(
                    baseUrl, apiKey, model, candidateLimit, minScore, timeoutSeconds, maxRetries);
        }
    }

    public static final class RetryBuilder {
        private int maxRetries;
        private long initialBackoffMs;
        private long maxBackoffMs;
        private long totalTimeoutMs;
        private int sameArgsCircuitLimit;
        private int sameToolCircuitLimit;

        private RetryBuilder(RetryProperties base) {
            this.maxRetries = base.maxRetries();
            this.initialBackoffMs = base.initialBackoffMs();
            this.maxBackoffMs = base.maxBackoffMs();
            this.totalTimeoutMs = base.totalTimeoutMs();
            this.sameArgsCircuitLimit = base.sameArgsCircuitLimit();
            this.sameToolCircuitLimit = base.sameToolCircuitLimit();
        }

        public RetryBuilder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public RetryBuilder initialBackoffMs(long initialBackoffMs) {
            this.initialBackoffMs = initialBackoffMs;
            return this;
        }

        public RetryBuilder maxBackoffMs(long maxBackoffMs) {
            this.maxBackoffMs = maxBackoffMs;
            return this;
        }

        public RetryBuilder totalTimeoutMs(long totalTimeoutMs) {
            this.totalTimeoutMs = totalTimeoutMs;
            return this;
        }

        public RetryBuilder sameArgsCircuitLimit(int sameArgsCircuitLimit) {
            this.sameArgsCircuitLimit = sameArgsCircuitLimit;
            return this;
        }

        public RetryBuilder sameToolCircuitLimit(int sameToolCircuitLimit) {
            this.sameToolCircuitLimit = sameToolCircuitLimit;
            return this;
        }

        public RetryProperties build() {
            return new RetryProperties(
                    maxRetries,
                    initialBackoffMs,
                    maxBackoffMs,
                    totalTimeoutMs,
                    sameArgsCircuitLimit,
                    sameToolCircuitLimit);
        }
    }

    public static final class RunStreamBuilder {
        private int terminalRetentionHours;
        private long reconcileIntervalMs;
        private long heartbeatIntervalMs;
        private long readBlockMs;
        private int readCount;
        private long maxPayloadBytesPerRun;
        private long maxBatchBytes;
        private long maxConnectionDurationMs;
        private int maxConnections;
        private int maxConnectionsPerUser;

        private RunStreamBuilder(RunStreamProperties base) {
            this.terminalRetentionHours = base.terminalRetentionHours();
            this.reconcileIntervalMs = base.reconcileIntervalMs();
            this.heartbeatIntervalMs = base.heartbeatIntervalMs();
            this.readBlockMs = base.readBlockMs();
            this.readCount = base.readCount();
            this.maxPayloadBytesPerRun = base.maxPayloadBytesPerRun();
            this.maxBatchBytes = base.maxBatchBytes();
            this.maxConnectionDurationMs = base.maxConnectionDurationMs();
            this.maxConnections = base.maxConnections();
            this.maxConnectionsPerUser = base.maxConnectionsPerUser();
        }

        public RunStreamBuilder terminalRetentionHours(int terminalRetentionHours) {
            this.terminalRetentionHours = terminalRetentionHours;
            return this;
        }

        public RunStreamBuilder reconcileIntervalMs(long reconcileIntervalMs) {
            this.reconcileIntervalMs = reconcileIntervalMs;
            return this;
        }

        public RunStreamBuilder heartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = heartbeatIntervalMs;
            return this;
        }

        public RunStreamBuilder readBlockMs(long readBlockMs) {
            this.readBlockMs = readBlockMs;
            return this;
        }

        public RunStreamBuilder readCount(int readCount) {
            this.readCount = readCount;
            return this;
        }

        public RunStreamBuilder maxPayloadBytesPerRun(long maxPayloadBytesPerRun) {
            this.maxPayloadBytesPerRun = maxPayloadBytesPerRun;
            return this;
        }

        public RunStreamBuilder maxBatchBytes(long maxBatchBytes) {
            this.maxBatchBytes = maxBatchBytes;
            return this;
        }

        public RunStreamBuilder maxConnectionDurationMs(long maxConnectionDurationMs) {
            this.maxConnectionDurationMs = maxConnectionDurationMs;
            return this;
        }

        public RunStreamBuilder maxConnections(int maxConnections) {
            this.maxConnections = maxConnections;
            return this;
        }

        public RunStreamBuilder maxConnectionsPerUser(int maxConnectionsPerUser) {
            this.maxConnectionsPerUser = maxConnectionsPerUser;
            return this;
        }

        public RunStreamProperties build() {
            return new RunStreamProperties(
                    terminalRetentionHours,
                    reconcileIntervalMs,
                    heartbeatIntervalMs,
                    readBlockMs,
                    readCount,
                    maxPayloadBytesPerRun,
                    maxBatchBytes,
                    maxConnectionDurationMs,
                    maxConnections,
                    maxConnectionsPerUser);
        }
    }

    public static final class RunWorkerBuilder {
        private boolean enabled;
        private int workerConcurrency;
        private int leaseSeconds;
        private int heartbeatSeconds;
        private int executionSeconds;
        private double cancelPollSeconds;
        private double queuePollSeconds;
        private double reclaimSeconds;
        private double toolTimeoutSeconds;
        private int toolConcurrency;
        private double shutdownDrainSeconds;
        private boolean contextCacheEnabled;
        private int contextCacheTtlSeconds;
        private int contextCacheMaxBytes;
        private int subagentDefaultMaxLlmRequests;
        private int subagentDefaultTimeoutSeconds;
        private int cancelGraceSeconds;

        private RunWorkerBuilder(RunWorkerProperties base) {
            this.enabled = base.enabled();
            this.workerConcurrency = base.workerConcurrency();
            this.leaseSeconds = base.leaseSeconds();
            this.heartbeatSeconds = base.heartbeatSeconds();
            this.executionSeconds = base.executionSeconds();
            this.cancelPollSeconds = base.cancelPollSeconds();
            this.queuePollSeconds = base.queuePollSeconds();
            this.reclaimSeconds = base.reclaimSeconds();
            this.toolTimeoutSeconds = base.toolTimeoutSeconds();
            this.toolConcurrency = base.toolConcurrency();
            this.shutdownDrainSeconds = base.shutdownDrainSeconds();
            this.contextCacheEnabled = base.contextCacheEnabled();
            this.contextCacheTtlSeconds = base.contextCacheTtlSeconds();
            this.contextCacheMaxBytes = base.contextCacheMaxBytes();
            this.subagentDefaultMaxLlmRequests = base.subagentDefaultMaxLlmRequests();
            this.subagentDefaultTimeoutSeconds = base.subagentDefaultTimeoutSeconds();
            this.cancelGraceSeconds = base.cancelGraceSeconds();
        }

        public RunWorkerBuilder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public RunWorkerBuilder workerConcurrency(int workerConcurrency) {
            this.workerConcurrency = workerConcurrency;
            return this;
        }

        public RunWorkerBuilder leaseSeconds(int leaseSeconds) {
            this.leaseSeconds = leaseSeconds;
            return this;
        }

        public RunWorkerBuilder heartbeatSeconds(int heartbeatSeconds) {
            this.heartbeatSeconds = heartbeatSeconds;
            return this;
        }

        public RunWorkerBuilder executionSeconds(int executionSeconds) {
            this.executionSeconds = executionSeconds;
            return this;
        }

        public RunWorkerBuilder cancelPollSeconds(double cancelPollSeconds) {
            this.cancelPollSeconds = cancelPollSeconds;
            return this;
        }

        public RunWorkerBuilder queuePollSeconds(double queuePollSeconds) {
            this.queuePollSeconds = queuePollSeconds;
            return this;
        }

        public RunWorkerBuilder reclaimSeconds(double reclaimSeconds) {
            this.reclaimSeconds = reclaimSeconds;
            return this;
        }

        public RunWorkerBuilder toolTimeoutSeconds(double toolTimeoutSeconds) {
            this.toolTimeoutSeconds = toolTimeoutSeconds;
            return this;
        }

        public RunWorkerBuilder toolConcurrency(int toolConcurrency) {
            this.toolConcurrency = toolConcurrency;
            return this;
        }

        public RunWorkerBuilder shutdownDrainSeconds(double shutdownDrainSeconds) {
            this.shutdownDrainSeconds = shutdownDrainSeconds;
            return this;
        }

        public RunWorkerBuilder contextCacheEnabled(boolean contextCacheEnabled) {
            this.contextCacheEnabled = contextCacheEnabled;
            return this;
        }

        public RunWorkerBuilder contextCacheTtlSeconds(int contextCacheTtlSeconds) {
            this.contextCacheTtlSeconds = contextCacheTtlSeconds;
            return this;
        }

        public RunWorkerBuilder contextCacheMaxBytes(int contextCacheMaxBytes) {
            this.contextCacheMaxBytes = contextCacheMaxBytes;
            return this;
        }

        public RunWorkerBuilder subagentDefaultMaxLlmRequests(int subagentDefaultMaxLlmRequests) {
            this.subagentDefaultMaxLlmRequests = subagentDefaultMaxLlmRequests;
            return this;
        }

        public RunWorkerBuilder subagentDefaultTimeoutSeconds(int subagentDefaultTimeoutSeconds) {
            this.subagentDefaultTimeoutSeconds = subagentDefaultTimeoutSeconds;
            return this;
        }

        public RunWorkerBuilder cancelGraceSeconds(int cancelGraceSeconds) {
            this.cancelGraceSeconds = cancelGraceSeconds;
            return this;
        }

        public RunWorkerProperties build() {
            return new RunWorkerProperties(
                    enabled,
                    workerConcurrency,
                    leaseSeconds,
                    heartbeatSeconds,
                    executionSeconds,
                    cancelPollSeconds,
                    queuePollSeconds,
                    reclaimSeconds,
                    toolTimeoutSeconds,
                    toolConcurrency,
                    shutdownDrainSeconds,
                    contextCacheEnabled,
                    contextCacheTtlSeconds,
                    contextCacheMaxBytes,
                    subagentDefaultMaxLlmRequests,
                    subagentDefaultTimeoutSeconds,
                    cancelGraceSeconds);
        }
    }

    public static final class SandboxBuilder {
        private SandboxMode mode;
        private String endpoint;
        private String authToken;
        private boolean toolEnabled;
        private boolean toolRequiresApproval;
        private int timeoutSeconds;
        private int maxTimeoutSeconds;
        private long maxInputTotalBytes;
        private long maxArtifactBytes;
        private long maxArtifactsTotalBytes;
        private int maxArtifacts;
        private int maxResponseBytes;

        private SandboxBuilder(SandboxProperties base) {
            this.mode = base.mode();
            this.endpoint = base.endpoint();
            this.authToken = base.authToken();
            this.toolEnabled = base.toolEnabled();
            this.toolRequiresApproval = base.toolRequiresApproval();
            this.timeoutSeconds = base.timeoutSeconds();
            this.maxTimeoutSeconds = base.maxTimeoutSeconds();
            this.maxInputTotalBytes = base.maxInputTotalBytes();
            this.maxArtifactBytes = base.maxArtifactBytes();
            this.maxArtifactsTotalBytes = base.maxArtifactsTotalBytes();
            this.maxArtifacts = base.maxArtifacts();
            this.maxResponseBytes = base.maxResponseBytes();
        }

        public SandboxBuilder mode(SandboxMode mode) {
            this.mode = mode;
            return this;
        }

        public SandboxBuilder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        public SandboxBuilder authToken(String authToken) {
            this.authToken = authToken;
            return this;
        }

        public SandboxBuilder toolEnabled(boolean toolEnabled) {
            this.toolEnabled = toolEnabled;
            return this;
        }

        public SandboxBuilder toolRequiresApproval(boolean toolRequiresApproval) {
            this.toolRequiresApproval = toolRequiresApproval;
            return this;
        }

        public SandboxBuilder timeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public SandboxBuilder maxTimeoutSeconds(int maxTimeoutSeconds) {
            this.maxTimeoutSeconds = maxTimeoutSeconds;
            return this;
        }

        public SandboxBuilder maxInputTotalBytes(long maxInputTotalBytes) {
            this.maxInputTotalBytes = maxInputTotalBytes;
            return this;
        }

        public SandboxBuilder maxArtifactBytes(long maxArtifactBytes) {
            this.maxArtifactBytes = maxArtifactBytes;
            return this;
        }

        public SandboxBuilder maxArtifactsTotalBytes(long maxArtifactsTotalBytes) {
            this.maxArtifactsTotalBytes = maxArtifactsTotalBytes;
            return this;
        }

        public SandboxBuilder maxArtifacts(int maxArtifacts) {
            this.maxArtifacts = maxArtifacts;
            return this;
        }

        public SandboxBuilder maxResponseBytes(int maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
            return this;
        }

        public SandboxProperties build() {
            return new SandboxProperties(
                    mode,
                    endpoint,
                    authToken,
                    toolEnabled,
                    toolRequiresApproval,
                    timeoutSeconds,
                    maxTimeoutSeconds,
                    maxInputTotalBytes,
                    maxArtifactBytes,
                    maxArtifactsTotalBytes,
                    maxArtifacts,
                    maxResponseBytes);
        }
    }

    public static final class SecurityBuilder {
        private Map<String, String> identityBoundParams;
        private IdentitySpoofingPolicy identitySpoofingPolicy;

        private SecurityBuilder(SecurityProperties base) {
            this.identityBoundParams = new LinkedHashMap<>(base.identityBoundParams());
            this.identitySpoofingPolicy = base.identitySpoofingPolicy();
        }

        public SecurityBuilder identityBoundParams(Map<String, String> identityBoundParams) {
            this.identityBoundParams = identityBoundParams;
            return this;
        }

        public SecurityBuilder identitySpoofingPolicy(
                IdentitySpoofingPolicy identitySpoofingPolicy) {
            this.identitySpoofingPolicy = identitySpoofingPolicy;
            return this;
        }

        public SecurityProperties build() {
            return new SecurityProperties(identityBoundParams, identitySpoofingPolicy);
        }
    }

    public static final class SkillBuilder {
        private String pythonExecutable;
        private String tempRoot;
        private int executionTimeoutSeconds;
        private double maxZipCompressionRatio;

        private SkillBuilder(SkillProperties base) {
            this.pythonExecutable = base.pythonExecutable();
            this.tempRoot = base.tempRoot();
            this.executionTimeoutSeconds = base.executionTimeoutSeconds();
            this.maxZipCompressionRatio = base.maxZipCompressionRatio();
        }

        public SkillBuilder pythonExecutable(String pythonExecutable) {
            this.pythonExecutable = pythonExecutable;
            return this;
        }

        public SkillBuilder tempRoot(String tempRoot) {
            this.tempRoot = tempRoot;
            return this;
        }

        public SkillBuilder executionTimeoutSeconds(int executionTimeoutSeconds) {
            this.executionTimeoutSeconds = executionTimeoutSeconds;
            return this;
        }

        public SkillBuilder maxZipCompressionRatio(double maxZipCompressionRatio) {
            this.maxZipCompressionRatio = maxZipCompressionRatio;
            return this;
        }

        public SkillProperties build() {
            return new SkillProperties(
                    pythonExecutable, tempRoot, executionTimeoutSeconds, maxZipCompressionRatio);
        }
    }

    public static final class StorageBuilder {
        private String endpoint;
        private String accessKey;
        private String secretKey;
        private String bucket;
        private boolean secure;

        private StorageBuilder(StorageProperties base) {
            this.endpoint = base.endpoint();
            this.accessKey = base.accessKey();
            this.secretKey = base.secretKey();
            this.bucket = base.bucket();
            this.secure = base.secure();
        }

        public StorageBuilder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        public StorageBuilder accessKey(String accessKey) {
            this.accessKey = accessKey;
            return this;
        }

        public StorageBuilder secretKey(String secretKey) {
            this.secretKey = secretKey;
            return this;
        }

        public StorageBuilder bucket(String bucket) {
            this.bucket = bucket;
            return this;
        }

        public StorageBuilder secure(boolean secure) {
            this.secure = secure;
            return this;
        }

        public StorageProperties build() {
            return new StorageProperties(endpoint, accessKey, secretKey, bucket, secure);
        }
    }

    public static final class ToolBuilder {
        private RetryProperties retry;
        private int historySearchDefaultLimit;
        private int historySearchMaxLimit;
        private int toolCallResultDefaultLength;
        private int toolCallResultMaxLength;

        private ToolBuilder(ToolProperties base) {
            this.retry = base.retry();
            this.historySearchDefaultLimit = base.historySearchDefaultLimit();
            this.historySearchMaxLimit = base.historySearchMaxLimit();
            this.toolCallResultDefaultLength = base.toolCallResultDefaultLength();
            this.toolCallResultMaxLength = base.toolCallResultMaxLength();
        }

        public ToolBuilder retry(RetryProperties retry) {
            this.retry = retry;
            return this;
        }

        public ToolBuilder historySearchDefaultLimit(int historySearchDefaultLimit) {
            this.historySearchDefaultLimit = historySearchDefaultLimit;
            return this;
        }

        public ToolBuilder historySearchMaxLimit(int historySearchMaxLimit) {
            this.historySearchMaxLimit = historySearchMaxLimit;
            return this;
        }

        public ToolBuilder toolCallResultDefaultLength(int toolCallResultDefaultLength) {
            this.toolCallResultDefaultLength = toolCallResultDefaultLength;
            return this;
        }

        public ToolBuilder toolCallResultMaxLength(int toolCallResultMaxLength) {
            this.toolCallResultMaxLength = toolCallResultMaxLength;
            return this;
        }

        public ToolProperties build() {
            return new ToolProperties(
                    retry,
                    historySearchDefaultLimit,
                    historySearchMaxLimit,
                    toolCallResultDefaultLength,
                    toolCallResultMaxLength);
        }
    }

    public static final class WorkersBuilder {
        private RunWorkerProperties run;
        private KnowledgeWorkerProperties knowledge;
        private MaintenanceWorkerProperties maintenance;

        private WorkersBuilder(WorkersProperties base) {
            this.run = base.run();
            this.knowledge = base.knowledge();
            this.maintenance = base.maintenance();
        }

        public WorkersBuilder run(RunWorkerProperties run) {
            this.run = run;
            return this;
        }

        public WorkersBuilder knowledge(KnowledgeWorkerProperties knowledge) {
            this.knowledge = knowledge;
            return this;
        }

        public WorkersBuilder maintenance(MaintenanceWorkerProperties maintenance) {
            this.maintenance = maintenance;
            return this;
        }

        public WorkersProperties build() {
            return new WorkersProperties(run, knowledge, maintenance);
        }
    }
}
