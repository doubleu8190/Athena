package com.athena.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.common.enums.SandboxMode;
import com.athena.config.MyBatisPlusConfig;
import com.athena.config.TestProperties;
import com.athena.config.WebMvcConfig;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.knowledge.entity.KnowledgeChunkEntity;
import com.athena.knowledge.entity.ProjectKnowledgeBaseEntity;
import com.athena.knowledge.model.KnowledgeModels;
import java.time.Instant;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class DelegatingSandboxExecutionClientTest {

    @Test
    void delegatingClient_properties_configs_andZeroCoveredEntities() {
        DelegatingSandboxExecutionClient localClient =
                new DelegatingSandboxExecutionClient(
                        SandboxProperties.defaults(), SkillProperties.defaults(), new OkHttpClient());
        assertThat(localClient.isRemote()).isFalse();
        assertThat(localClient.isIsolatedRuntimeAvailable()).isFalse();

        DelegatingSandboxExecutionClient remoteNoEndpoint =
                new DelegatingSandboxExecutionClient(
                        TestProperties.sandbox().mode(SandboxMode.REMOTE).build(),
                        SkillProperties.defaults(),
                        new OkHttpClient());
        assertThat(remoteNoEndpoint.isRemote()).isTrue();
        assertThat(remoteNoEndpoint.isIsolatedRuntimeAvailable()).isFalse();

        DelegatingSandboxExecutionClient remoteReady =
                new DelegatingSandboxExecutionClient(
                        TestProperties.sandbox()
                                .mode(SandboxMode.REMOTE)
                                .endpoint("http://sandbox:8080")
                                .authToken("secret")
                                .build(),
                        SkillProperties.defaults(),
                        new OkHttpClient());
        assertThat(remoteReady.isIsolatedRuntimeAvailable()).isTrue();

        // Properties record accessors
        EmbeddingProperties embedding =
                TestProperties.embedding()
                        .baseUrl("http://embed")
                        .apiKey("k")
                        .model("m")
                        .dimensions(1024)
                        .sendDimensions(false)
                        .timeoutSeconds(30.0)
                        .batchSize(16)
                        .build();
        assertThat(embedding.baseUrl()).isEqualTo("http://embed");
        assertThat(embedding.apiKey()).isEqualTo("k");
        assertThat(embedding.model()).isEqualTo("m");
        assertThat(embedding.dimensions()).isEqualTo(1024);
        assertThat(embedding.sendDimensions()).isFalse();
        assertThat(embedding.timeoutSeconds()).isEqualTo(30.0);
        assertThat(embedding.batchSize()).isEqualTo(16);

        RerankProperties rerank =
                TestProperties.rerank()
                        .baseUrl("http://rerank")
                        .apiKey("k")
                        .model("bge")
                        .candidateLimit(32)
                        .minScore(0.3)
                        .timeoutSeconds(20.0)
                        .maxRetries(2)
                        .build();
        assertThat(rerank.baseUrl()).isEqualTo("http://rerank");
        assertThat(rerank.apiKey()).isEqualTo("k");
        assertThat(rerank.model()).isEqualTo("bge");
        assertThat(rerank.candidateLimit()).isEqualTo(32);
        assertThat(rerank.minScore()).isEqualTo(0.3);
        assertThat(rerank.timeoutSeconds()).isEqualTo(20.0);
        assertThat(rerank.maxRetries()).isEqualTo(2);

        // Config beans
        MyBatisPlusConfig mpConfig = new MyBatisPlusConfig();
        assertThat(mpConfig.mybatisPlusInterceptor()).isNotNull();
        assertThat(new WebMvcConfig().systemUtcClock()).isNotNull();

        // Entities
        Instant now = Instant.now();
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId("ck_1");
        chunk.setDocumentId("doc_1");
        chunk.setVersionId("ver_1");
        chunk.setOrdinal(0);
        chunk.setContent("hello");
        chunk.setTokenCount(2);
        chunk.setLocator(KnowledgeModels.ChunkLocator.pdfPage(1));
        assertThat(chunk.getId()).isEqualTo("ck_1");
        assertThat(chunk.getDocumentId()).isEqualTo("doc_1");
        assertThat(chunk.getVersionId()).isEqualTo("ver_1");
        assertThat(chunk.getOrdinal()).isEqualTo(0);
        assertThat(chunk.getContent()).isEqualTo("hello");
        assertThat(chunk.getTokenCount()).isEqualTo(2);
        assertThat(chunk.getLocator().page()).isEqualTo(1);

        ProjectKnowledgeBaseEntity pkb = new ProjectKnowledgeBaseEntity();
        pkb.setProjectId("proj_1");
        pkb.setKnowledgeBaseId("kb_1");
        pkb.setCreatedAt(now);
        assertThat(pkb.getProjectId()).isEqualTo("proj_1");
        assertThat(pkb.getKnowledgeBaseId()).isEqualTo("kb_1");
        assertThat(pkb.getCreatedAt()).isEqualTo(now);

        // VisibilityGrant DTOs
        GrantTargetType targetType = GrantTargetType.values()[0];
        com.athena.access.enums.ResourceType resType = com.athena.access.enums.ResourceType.values()[0];
        VisibilityGrant g = new VisibilityGrant("g_1", resType, "res_1", targetType, "usr_1", false, now);
        assertThat(KnowledgeModels.VisibilityGrantResponse.fromDomain(g).targetId()).isEqualTo("usr_1");
        assertThat(com.athena.access.model.AccessModels.VisibilityGrantDto.fromDomain(g).targetId()).isEqualTo("usr_1");
        assertThat(new com.athena.access.model.AccessModels.VisibilityGrantRequestDto(targetType, "usr_1", false)
                .toDomain()
                .targetId())
                .isEqualTo("usr_1");

        // LlmModelValidator scenario normalization
        assertThat(com.athena.llm.model.LlmModelValidator.normalizeOptionalScenarioText("  ", 100)).isNull();
        assertThat(com.athena.llm.model.LlmModelValidator.normalizeOptionalScenarioText(" coding ", 100))
                .isEqualTo("coding");
    }
}
