package com.athena.llm.service;





import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.enums.LlmProtocol;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;

class ModelProfileServiceTest {

    private static final byte[] KEY_32 = new byte[32];

    static {
        for (int i = 0; i < 32; i++) {
            KEY_32[i] = (byte) (i + 1);
        }
    }

    private LlmModelProfileVersionMapper profileMapper;
    private LlmDefaultModelProfileMapper defaultMapper;
    private LlmCompressionPolicyVersionMapper policyVersionMapper;
    private LlmCurrentCompressionPolicyMapper currentPolicyMapper;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private SecretCipher secretCipher;
    private ModelProfileService service;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        profileMapper = mock(LlmModelProfileVersionMapper.class);
        defaultMapper = mock(LlmDefaultModelProfileMapper.class);
        policyVersionMapper = mock(LlmCompressionPolicyVersionMapper.class);
        currentPolicyMapper = mock(LlmCurrentCompressionPolicyMapper.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);
        secretCipher = new SecretCipher(KEY_32, 1);

        service =
                new ModelProfileService(
                        profileMapper,
                        defaultMapper,
                        policyVersionMapper,
                        currentPolicyMapper,
                        authSessionMapper,
                        userMapper,
                        secretCipher,
                        Clock.fixed(now, ZoneOffset.UTC));

        AuthSessionEntity activeSession = new AuthSessionEntity();
        activeSession.setId("ses_sa");
        activeSession.setUserId("usr_sa");
        activeSession.setExpiresAt(now.plusSeconds(3600));
        when(authSessionMapper.selectOne(any())).thenReturn(activeSession);

        UserEntity activeAdmin = new UserEntity();
        activeAdmin.setId("usr_sa");
        activeAdmin.setRole(UserRole.SUPER_ADMIN);
        activeAdmin.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(activeAdmin);
    }

    private AuthContext adminActor() {
        return new AuthContext(
                new AuthUser(
                        "usr_sa",
                        "sa@corp.com",
                        "SuperAdmin",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_sa");
    }

    @Test
    void createSealsApiKeyAndResolvesRuntimeCredentials() {
        ModelProfileCreateRequest req =
                new ModelProfileCreateRequest(
                        "GPT-4o",
                        "https://api.openai.com/v1",
                        "gpt-4o",
                        "sk-super-secret-key",
                        128_000,
                        TokenizerEncoding.O200K_BASE,
                        true,
                        true,
                        true,
                        4096,
                        60,
                        300,
                        4,
                        0.3,
                        true,
                        "通用旗舰",
                        "适合复杂推理",
                        true);

        ModelProfileResponse resp = service.create(adminActor(), req);
        assertEquals("GPT-4o", resp.name());
        assertEquals(LlmProtocol.CHAT_COMPLETIONS, resp.protocol());

        ArgumentCaptor<LlmModelProfileVersionEntity> captor =
                ArgumentCaptor.forClass(LlmModelProfileVersionEntity.class);
        verify(profileMapper).insert(captor.capture());
        LlmModelProfileVersionEntity saved = captor.getValue();

        assertNotNull(saved.getApiKeyCiphertext());
        assertNotNull(saved.getApiKeyNonce());
        assertEquals(1, saved.getApiKeyEncryptionKeyVersion());

        when(profileMapper.selectById(saved.getId())).thenReturn(saved);
        RuntimeModelProfile runtime = service.resolveRuntimeCredentials(saved.getId());
        assertEquals("sk-super-secret-key", runtime.apiKey());
        assertEquals("gpt-4o", runtime.model());

        ModelSnapshot snapshot = service.buildModelSnapshot(saved.getId());
        assertEquals(saved.getId(), snapshot.id());
        assertEquals("通用旗舰", snapshot.scenarioLabel());
        assertTrue(snapshot.supportsVision());
    }

    @Test
    void patchWithoutApiKeyOrNullApiKeyPreservesOriginalCiphertext() throws Exception {
        LlmModelProfileVersionEntity existing = new LlmModelProfileVersionEntity();
        existing.setId("llmprof_1");
        existing.setName("OldName");
        existing.setProtocol(LlmProtocol.CHAT_COMPLETIONS);
        existing.setBaseUrl("https://api.openai.com/v1");
        existing.setModel("gpt-4o");
        SecretCipher.SealedSecrets sealed =
                secretCipher.seal(
                        "llmprof_1",
                        com.athena.common.enums.SecretPurpose.LLM_API_KEY,
                        java.util.Map.of("api_key", "sk-original"));
        byte[] origCiphertext = sealed.ciphertext().clone();
        byte[] origNonce = sealed.nonce().clone();
        existing.setApiKeyCiphertext(sealed.ciphertext());
        existing.setApiKeyNonce(sealed.nonce());
        existing.setApiKeyEncryptionKeyVersion(1);
        existing.setContextWindowTokens(128_000);
        existing.setTokenizerEncoding(TokenizerEncoding.O200K_BASE);
        existing.setSupportsStream(true);
        existing.setSupportsTools(true);
        existing.setSupportsParallelToolCalls(false);
        existing.setMaxOutputTokens(4096);
        existing.setRequestTimeoutSeconds(60);
        existing.setExecutionTimeoutSeconds(300);
        existing.setMaxConcurrency(4);
        existing.setEnabled(true);
        existing.setVisibleToUsers(true);
        existing.setSupportsVision(false);
        existing.setVersion(1);
        existing.setCreatedAt(now);
        existing.setUpdatedAt(now);

        when(profileMapper.selectActiveByIdForUpdate("llmprof_1")).thenReturn(existing);

        ObjectMapper mapper = new ObjectMapper();
        ModelProfileUpdatePatch patch =
                ModelProfileUpdatePatch.fromJsonNode(
                        mapper.readTree("{\"name\":\"NewName\",\"api_key\":null}"));

        ModelProfileResponse updated = service.update(adminActor(), "llmprof_1", patch);
        assertEquals("NewName", updated.name());
        assertEquals(2, updated.version());
        assertArrayEquals(origCiphertext, existing.getApiKeyCiphertext());
        assertArrayEquals(origNonce, existing.getApiKeyNonce());
    }

    @Test
    void listUserCatalogReturnsSanitizedModelsOnly() {
        LlmModelProfileVersionEntity visible = new LlmModelProfileVersionEntity();
        visible.setId("llmprof_vis");
        visible.setName("推理模型");
        visible.setScenarioLabel("深度推理");
        visible.setScenarioDescription("擅长分析");
        visible.setSupportsVision(true);
        visible.setEnabled(true);
        visible.setVisibleToUsers(true);

        when(profileMapper.selectList(any())).thenReturn(List.of(visible));
        when(defaultMapper.selectActiveDefaultProfileId()).thenReturn("llmprof_vis");

        UserModelCatalogResponse catalog = service.listUserCatalog();
        assertEquals("llmprof_vis", catalog.defaultModelId());
        assertEquals(1, catalog.items().size());
        assertTrue(catalog.items().get(0).isDefault());
        assertEquals("深度推理", catalog.items().get(0).scenarioLabel());
        assertFalse(catalog.items().get(0).toString().contains("api_key"));
    }

    @Test
    void deleteRejectsDefaultModelWith409Conflict() {
        LlmModelProfileVersionEntity row = new LlmModelProfileVersionEntity();
        row.setId("llmprof_def");
        when(profileMapper.selectActiveByIdForUpdate("llmprof_def")).thenReturn(row);

        LlmDefaultModelProfileEntity def = new LlmDefaultModelProfileEntity();
        def.setSingletonId(1);
        def.setModelProfileId("llmprof_def");
        when(defaultMapper.selectForUpdate()).thenReturn(def);

        DomainException ex =
                assertThrows(
                        DomainException.class, () -> service.delete(adminActor(), "llmprof_def"));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("model_profile_in_use_as_default", ex.getCode());
    }
}
