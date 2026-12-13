package com.athena.config;

import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.FeishuProperties;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 统一在 Spring 装配入口从 AthenaProperties 提取最小配置切片，避免业务组件直接依赖全量配置
@Configuration
public class AthenaPropertiesConfig {

    @Bean
    public RedisProperties athenaRedisProperties(AthenaProperties properties) {
        return properties.getRedis();
    }

    @Bean
    public FeishuProperties feishuProperties(AthenaProperties properties) {
        return properties.getFeishu();
    }

    @Bean
    public LlmProperties llmProperties(AthenaProperties properties) {
        return properties.getLlm();
    }

    @Bean
    public McpProperties mcpProperties(AthenaProperties properties) {
        return properties.getMcp();
    }

    @Bean
    public SkillProperties skillProperties(AthenaProperties properties) {
        return properties.getSkill();
    }

    @Bean
    public SandboxProperties sandboxProperties(AthenaProperties properties) {
        return properties.getSandbox();
    }

    @Bean
    public StorageProperties storageProperties(AthenaProperties properties) {
        return properties.getStorage();
    }

    @Bean
    public EmbeddingProperties embeddingProperties(AthenaProperties properties) {
        return properties.getEmbedding();
    }

    @Bean
    public QdrantProperties qdrantProperties(AthenaProperties properties) {
        return properties.getQdrant();
    }

    @Bean
    public RerankProperties rerankProperties(AthenaProperties properties) {
        return properties.getRerank();
    }

    @Bean
    public OcrProperties ocrProperties(AthenaProperties properties) {
        return properties.getOcr();
    }

    @Bean
    public WorkersProperties workersProperties(AthenaProperties properties) {
        return properties.getWorkers();
    }

    @Bean
    public RunWorkerProperties runWorkerProperties(AthenaProperties properties) {
        return properties.getWorkers().getRun();
    }

    @Bean
    public KnowledgeWorkerProperties knowledgeWorkerProperties(AthenaProperties properties) {
        return properties.getWorkers().getKnowledge();
    }

    @Bean
    public MaintenanceWorkerProperties maintenanceWorkerProperties(AthenaProperties properties) {
        return properties.getWorkers().getMaintenance();
    }

    @Bean
    public GuardrailsProperties guardrailsProperties(AthenaProperties properties) {
        return properties.getGuardrails();
    }

    @Bean
    public HttpClientProperties httpClientProperties(AthenaProperties properties) {
        return properties.getHttpClient();
    }

    @Bean
    public SecurityProperties securityProperties(AthenaProperties properties) {
        return properties.getSecurity();
    }

    @Bean
    public RunStreamProperties runStreamProperties(AthenaProperties properties) {
        return properties.getRunStream();
    }

    @Bean
    public EvalProperties evalProperties(AthenaProperties properties) {
        return properties.getEval();
    }

    @Bean
    public ToolProperties toolProperties(AthenaProperties properties) {
        return properties.getTool();
    }

    @Bean
    public RetryProperties toolRetryProperties(AthenaProperties properties) {
        return properties.getTool().getRetry();
    }
}
