package com.athena.config;

import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.HttpClientProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.config.properties.WorkersProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.ResponseCookie;

@ConfigurationProperties(prefix = "athena")
public class AthenaProperties {

    private String env = "development";
    private boolean cookieSecure = false;
    private String sessionCookieName = "athena_session";
    private long sessionTtlSeconds = 7L * 24L * 60L * 60L;
    private long rememberSessionTtlSeconds = 30L * 24L * 60L * 60L;
    private long oauthStateTtlSeconds = 300L;
    private String publicOrigin;
    private boolean authMockEnabled = false;
    private RedisProperties redis = new RedisProperties();
    private FeishuProperties feishu = new FeishuProperties();
    private LlmProperties llm = new LlmProperties();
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

    public String getSessionCookieName() {
        return sessionCookieName;
    }

    public void setSessionCookieName(String sessionCookieName) {
        if (sessionCookieName != null && !sessionCookieName.isBlank()) {
            String normalized = sessionCookieName.trim();
            ResponseCookie.from(normalized, "").build();
            this.sessionCookieName = normalized;
        }
    }

    public long getSessionTtlSeconds() {
        return sessionTtlSeconds;
    }

    public void setSessionTtlSeconds(long sessionTtlSeconds) {
        this.sessionTtlSeconds = validatePositiveIntSeconds("sessionTtlSeconds", sessionTtlSeconds);
    }

    public long getRememberSessionTtlSeconds() {
        return rememberSessionTtlSeconds;
    }

    public void setRememberSessionTtlSeconds(long rememberSessionTtlSeconds) {
        this.rememberSessionTtlSeconds = validatePositiveIntSeconds("rememberSessionTtlSeconds",
                rememberSessionTtlSeconds);
    }

    public long getOauthStateTtlSeconds() {
        return oauthStateTtlSeconds;
    }

    public void setOauthStateTtlSeconds(long oauthStateTtlSeconds) {
        this.oauthStateTtlSeconds = validatePositiveIntSeconds("oauthStateTtlSeconds", oauthStateTtlSeconds);
    }

    private static long validatePositiveIntSeconds(String fieldName, long value) {
        if (value <= 0L || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    fieldName + " must be between 1 and " + Integer.MAX_VALUE + ", got: " + value);
        }
        return value;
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

    public LlmProperties getLlm() {
        return llm;
    }

    public void setLlm(LlmProperties llm) {
        this.llm = llm != null ? llm : new LlmProperties();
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

    public HttpClientProperties getHttpClient() {
        return httpClient;
    }

    public void setHttpClient(HttpClientProperties httpClient) {
        this.httpClient = httpClient != null ? httpClient : new HttpClientProperties();
    }

    public SecurityProperties getSecurity() {
        return security;
    }

    public void setSecurity(SecurityProperties security) {
        this.security = security != null ? security : new SecurityProperties();
    }

    public RunStreamProperties getRunStream() {
        return runStream;
    }

    public void setRunStream(RunStreamProperties runStream) {
        this.runStream = runStream != null ? runStream : new RunStreamProperties();
    }

    public EvalProperties getEval() {
        return eval;
    }

    public void setEval(EvalProperties eval) {
        this.eval = eval;
    }

    public ToolProperties getTool() {
        return tool;
    }

    public void setTool(ToolProperties tool) {
        this.tool = tool;
    }
}
