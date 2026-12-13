package com.athena.llm.service;





import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.enums.LlmProtocol;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.enums.SecretPurpose;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ModelProfileServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private LlmModelProfileVersionMapper profileMapper;
    private LlmDefaultModelProfileMapper defaultMapper;
    private LlmCompressionPolicyVersionMapper policyVersionMapper;
    private LlmCurrentCompressionPolicyMapper currentPolicyMapper;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private SecretCipher secretCipher;
    private ModelProfileService service;
    private AuthContext adminActor;

    @BeforeEach
    void setUp() {
        profileMapper = mock(LlmModelProfileVersionMapper.class);
        defaultMapper = mock(LlmDefaultModelProfileMapper.class);
        policyVersionMapper = mock(LlmCompressionPolicyVersionMapper.class);
        currentPolicyMapper = mock(LlmCurrentCompressionPolicyMapper.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);
        String keyB64 = Base64.getEncoder().encodeToString(new byte[32]);
        secretCipher = SecretCipher.fromEncodedKey(keyB64, 1);

        service = new ModelProfileService(
                profileMapper,
                defaultMapper,
                policyVersionMapper,
                currentPolicyMapper,
                authSessionMapper,
                userMapper,
                secretCipher,
                Clock.fixed(NOW, ZoneOffset.UTC));
        adminActor = new AuthContext(
                new AuthUser("u_admin", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
    }

    private void stubAdmin() {
        AuthSessionEntity ses = new AuthSessionEntity();
        ses.setId("ses_1");
        when(authSessionMapper.selectOne(any())).thenReturn(ses);
        UserEntity user = new UserEntity();
        user.setId("u_admin");
        user.setRole(UserRole.SUPER_ADMIN);
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(user);
    }

    private LlmModelProfileVersionEntity sealedProfile(String id) {
        SecretCipher.SealedSecrets sealed = secretCipher.seal(id, SecretPurpose.LLM_API_KEY, Map.of("api_key", "sk-secret-123"));
        LlmModelProfileVersionEntity e = new LlmModelProfileVersionEntity();
        e.setId(id);
        e.setName("GPT-4o");
        e.setProtocol(LlmProtocol.CHAT_COMPLETIONS);
        e.setBaseUrl("https://api.openai.com/v1");
        e.setModel("gpt-4o");
        e.setApiKeyCiphertext(sealed.ciphertext());
        e.setApiKeyNonce(sealed.nonce());
        e.setApiKeyEncryptionKeyVersion(sealed.keyVersion());
        e.setContextWindowTokens(128000);
        e.setTokenizerEncoding(TokenizerEncoding.O200K_BASE);
        e.setSupportsStream(true);
        e.setSupportsTools(true);
        e.setSupportsParallelToolCalls(true);
        e.setMaxOutputTokens(4096);
        e.setRequestTimeoutSeconds(60);
        e.setExecutionTimeoutSeconds(300);
        e.setMaxConcurrency(4);
        e.setTemperature(0.7);
        e.setEnabled(true);
        e.setVisibleToUsers(true);
        e.setScenarioLabel("General");
        e.setScenarioDescription("Daily tasks");
        e.setSupportsVision(true);
        e.setVersion(1);
        e.setCreatedAt(NOW);
        e.setUpdatedAt(NOW);
        return e;
    }

    @Test
    void listWithDefault_andListUserCatalog() {
        stubAdmin();
        LlmModelProfileVersionEntity p1 = sealedProfile("llmprof_1");
        when(profileMapper.selectList(any())).thenReturn(List.of(p1));
        when(defaultMapper.selectActiveDefaultProfileId()).thenReturn("llmprof_1");

        ModelProfileListResponse adminList = service.listWithDefault(adminActor);
        assertThat(adminList.defaultProfileId()).isEqualTo("llmprof_1");
        assertThat(adminList.items()).hasSize(1);

        UserModelCatalogResponse catalog = service.listUserCatalog();
        assertThat(catalog.defaultModelId()).isEqualTo("llmprof_1");
        assertThat(catalog.items().get(0).isDefault()).isTrue();
    }

    @Test
    void setEnabled_delete_setDefault_andReferenceGuards() {
        stubAdmin();
        LlmModelProfileVersionEntity p1 = sealedProfile("llmprof_1");
        when(profileMapper.selectActiveByIdForUpdate("llmprof_1")).thenReturn(p1);

        // Guarded by default profile
        LlmDefaultModelProfileEntity defRow = new LlmDefaultModelProfileEntity();
        defRow.setModelProfileId("llmprof_1");
        when(defaultMapper.selectForUpdate()).thenReturn(defRow);
        assertThatThrownBy(() -> service.setEnabled(adminActor, "llmprof_1", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("model_profile_in_use_as_default")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Guarded by compression policy
        when(defaultMapper.selectForUpdate()).thenReturn(null);
        LlmCurrentCompressionPolicyEntity cp = new LlmCurrentCompressionPolicyEntity();
        cp.setPolicyVersionId("cmpol_1");
        LlmCompressionPolicyVersionEntity cpv = new LlmCompressionPolicyVersionEntity();
        cpv.setId("cmpol_1");
        cpv.setCompressionModelProfileId("llmprof_1");
        when(currentPolicyMapper.selectForUpdate()).thenReturn(cp);
        when(policyVersionMapper.selectById("cmpol_1")).thenReturn(cpv);
        assertThatThrownBy(() -> service.setEnabled(adminActor, "llmprof_1", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("model_profile_in_use_by_compression_policy");

        // Guarded by subagent on delete
        when(currentPolicyMapper.selectForUpdate()).thenReturn(null);
        when(profileMapper.countActiveSubagentsByModelProfileId("llmprof_1")).thenReturn(1L);
        assertThatThrownBy(() -> service.delete(adminActor, "llmprof_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("model_profile_in_use_by_subagent");

        // setEnabled(false) succeeds when unreferenced
        ModelProfileResponse disabled = service.setEnabled(adminActor, "llmprof_1", false);
        assertThat(disabled.enabled()).isFalse();

        // setDefault fails when disabled, succeeds when enabled
        assertThatThrownBy(() -> service.setDefault(adminActor, "llmprof_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("llm_model_profile_not_found");
        p1.setEnabled(true);
        service.setDefault(adminActor, "llmprof_1");
        verify(defaultMapper).upsertDefault("llmprof_1");

        // delete succeeds when unreferenced
        when(profileMapper.countActiveSubagentsByModelProfileId("llmprof_1")).thenReturn(0L);
        service.delete(adminActor, "llmprof_1");
        assertThat(p1.getDeletedAt()).isEqualTo(NOW);
    }

    @Test
    void compressionPolicy_buildSnapshot_andResolveRuntimeCredentials() {
        stubAdmin();
        LlmModelProfileVersionEntity p1 = sealedProfile("llmprof_1");
        when(profileMapper.selectEnabledByIdForShare("llmprof_1")).thenReturn(p1);

        CompressionPolicyResponse setResp = service.setCompressionPolicy(
                adminActor, new CompressionPolicyRequest("llmprof_1", 10000L, 0.3, 4000L, 0.2, 2000L));
        assertThat(setResp.compressionModelProfileId()).isEqualTo("llmprof_1");
        verify(policyVersionMapper).insert(any(LlmCompressionPolicyVersionEntity.class));
        verify(currentPolicyMapper).upsertCurrent(any());

        when(currentPolicyMapper.selectCurrentPolicyVersion()).thenReturn(null);
        assertThat(service.getCompressionPolicy(adminActor).compressionModelProfileId()).isNull();
        assertThat(service.getCurrentCompressionPolicyEntity()).isNull();
        assertThat(service.getCompressionPolicyEntity(null)).isNull();

        // buildModelSnapshot & resolveRuntimeCredentials
        when(defaultMapper.selectActiveDefaultProfileId()).thenReturn("llmprof_1");
        when(profileMapper.selectById("llmprof_1")).thenReturn(p1);
        ModelSnapshot snap = service.buildModelSnapshot(null);
        assertThat(snap.id()).isEqualTo("llmprof_1");

        RuntimeModelProfile runtime = service.resolveRuntimeCredentials("llmprof_1");
        assertThat(runtime.apiKey()).isEqualTo("sk-secret-123");
    }

    @Test
    void createAndUpdate_validatesAndRotatesApiKey() {
        stubAdmin();
        ModelProfileCreateRequest createReq = new ModelProfileCreateRequest(
                "Claude", "https://api.example.com/v1", "claude-3", "sk-initial-key",
                200000, TokenizerEncoding.CL100K_BASE, true, true, true, 4096, 60, 300, 4, 0.5, true, "Coding", "Code tasks", false);
        ModelProfileResponse created = service.create(adminActor, createReq);
        assertThat(created.name()).isEqualTo("Claude");
        verify(profileMapper).insert(any(LlmModelProfileVersionEntity.class));

        // Update with version conflict & with new apiKey
        LlmModelProfileVersionEntity p1 = sealedProfile("llmprof_1");
        when(profileMapper.selectActiveByIdForUpdate("llmprof_1")).thenReturn(p1);
        var mapper = com.athena.config.JacksonConfig.sharedJsonMapper();

        ModelProfileUpdatePatch conflictPatch = ModelProfileUpdatePatch.fromJsonNode(
                mapper.valueToTree(Map.of("expected_version", 99, "name", "Other")));
        assertThatThrownBy(() -> service.update(adminActor, "llmprof_1", conflictPatch))
                .isInstanceOf(DomainException.class)
                .hasMessage("model_profile_version_conflict");

        ModelProfileUpdatePatch okPatch = ModelProfileUpdatePatch.fromJsonNode(
                mapper.valueToTree(Map.of("expected_version", 1, "name", "GPT-4o Updated", "api_key", "sk-rotated-key")));
        ModelProfileResponse updated = service.update(adminActor, "llmprof_1", okPatch);
        assertThat(updated.name()).isEqualTo("GPT-4o Updated");
        assertThat(updated.version()).isEqualTo(2);
    }
}
