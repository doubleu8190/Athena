package com.athena.sandbox;

import com.athena.common.enums.SandboxMode;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.enums.GrantTargetType;
import com.athena.config.AthenaProperties;
import com.athena.config.MyBatisPlusConfig;
import com.athena.config.WebMvcConfig;
import com.athena.knowledge.entity.KnowledgeChunkEntity;
import com.athena.knowledge.entity.ProjectKnowledgeBaseEntity;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.llm.model.LlmModels;
import com.athena.skill.model.SkillModels;
import java.time.Instant;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class DelegatingSandboxExecutionClientTest {

    @Test
    void delegatingClient_properties_configs_andZeroCoveredEntities() {
        AthenaProperties props = new AthenaProperties();
        DelegatingSandboxExecutionClient client =
                new DelegatingSandboxExecutionClient(
                        props.getSandbox(), props.getSkill(), new OkHttpClient());
        assertThat(client.isRemote()).isFalse();
        assertThat(client.isIsolatedRuntimeAvailable()).isFalse();

        props.getSandbox().setMode(SandboxMode.REMOTE);
        assertThat(client.isRemote()).isTrue();
        assertThat(client.isIsolatedRuntimeAvailable()).isFalse();
        props.getSandbox().setEndpoint("http://sandbox:8080");
        props.getSandbox().setAuthToken("secret");
        assertThat(client.isIsolatedRuntimeAvailable()).isTrue();

        // Properties getters/setters
        props.getEmbedding().setBaseUrl("http://embed");
        props.getEmbedding().setApiKey("k");
        props.getEmbedding().setModel("m");
        props.getEmbedding().setDimensions(1024);
        props.getEmbedding().setSendDimensions(false);
        props.getEmbedding().setTimeoutSeconds(30.0);
        props.getEmbedding().setBatchSize(16);
        assertThat(props.getEmbedding().getBaseUrl()).isEqualTo("http://embed");
        assertThat(props.getEmbedding().getApiKey()).isEqualTo("k");
        assertThat(props.getEmbedding().getModel()).isEqualTo("m");
        assertThat(props.getEmbedding().getDimensions()).isEqualTo(1024);
        assertThat(props.getEmbedding().isSendDimensions()).isFalse();
        assertThat(props.getEmbedding().getTimeoutSeconds()).isEqualTo(30.0);
        assertThat(props.getEmbedding().getBatchSize()).isEqualTo(16);

        props.getRerank().setBaseUrl("http://rerank");
        props.getRerank().setApiKey("k");
        props.getRerank().setModel("bge");
        props.getRerank().setCandidateLimit(32);
        props.getRerank().setMinScore(0.3);
        props.getRerank().setTimeoutSeconds(20.0);
        props.getRerank().setMaxRetries(2);
        assertThat(props.getRerank().getBaseUrl()).isEqualTo("http://rerank");
        assertThat(props.getRerank().getApiKey()).isEqualTo("k");
        assertThat(props.getRerank().getModel()).isEqualTo("bge");
        assertThat(props.getRerank().getCandidateLimit()).isEqualTo(32);
        assertThat(props.getRerank().getMinScore()).isEqualTo(0.3);
        assertThat(props.getRerank().getTimeoutSeconds()).isEqualTo(20.0);
        assertThat(props.getRerank().getMaxRetries()).isEqualTo(2);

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
