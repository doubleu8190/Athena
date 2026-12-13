package com.athena.llm.service;



import com.athena.llm.enums.TokenizerEncoding;
import com.athena.security.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.config.AthenaProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModelProfileServiceUpdateTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ModelProfileUpdatePatch patchOf(Map<String, Object> map) {
        return ModelProfileUpdatePatch.fromJsonNode(MAPPER.valueToTree(map));
    }

    @Test
    void update_andInitCipher_coverConflictsKeyRotationAndPreservation() {
        LlmModelProfileVersionMapper profileMapper = mock(LlmModelProfileVersionMapper.class);
        LlmDefaultModelProfileMapper defaultMapper = mock(LlmDefaultModelProfileMapper.class);
        LlmCompressionPolicyVersionMapper policyVersionMapper = mock(LlmCompressionPolicyVersionMapper.class);
        LlmCurrentCompressionPolicyMapper currentPolicyMapper = mock(LlmCurrentCompressionPolicyMapper.class);
        AuthSessionMapper authSessionMapper = mock(AuthSessionMapper.class);
        UserMapper userMapper = mock(UserMapper.class);

        // Cover autowired constructor with valid key and blank key
        AthenaProperties blankProps = new AthenaProperties();
        assertThat(new ModelProfileService(
                profileMapper, defaultMapper, policyVersionMapper, currentPolicyMapper,
                authSessionMapper, userMapper, blankProps, Clock.fixed(NOW, ZoneOffset.UTC))).isNotNull();

        String b64Key = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
        AthenaProperties props = new AthenaProperties();
        props.getMcp().setSecretKey(b64Key);
        props.getMcp().setSecretKeyVersion(1);
        ModelProfileService service = new ModelProfileService(
                profileMapper, defaultMapper, policyVersionMapper, currentPolicyMapper,
                authSessionMapper, userMapper, props, Clock.fixed(NOW, ZoneOffset.UTC));

        AuthContext admin = new AuthContext(
                new AuthUser("usr_1", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, null, null, null, NOW, NOW),
                "as_1");
        AuthSessionEntity authSess = new AuthSessionEntity();
        authSess.setId("as_1");
        authSess.setUserId("usr_1");
        authSess.setExpiresAt(NOW.plusSeconds(3600));
        when(authSessionMapper.selectOne(any())).thenReturn(authSess);
        UserEntity adminUser = new UserEntity();
        adminUser.setId("usr_1");
        adminUser.setRole(UserRole.SUPER_ADMIN);
        adminUser.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(adminUser);

        LlmModelProfileVersionEntity row = new LlmModelProfileVersionEntity();
        row.setId("llmprof_1");
        row.setName("GPT-4o");
        row.setBaseUrl("https://api.openai.com/v1");
        row.setModel("gpt-4o");
        row.setContextWindowTokens(128000);
        row.setTokenizerEncoding(TokenizerEncoding.O200K_BASE);
        row.setSupportsStream(true);
        row.setSupportsTools(true);
        row.setSupportsParallelToolCalls(true);
        row.setMaxOutputTokens(4096);
        row.setRequestTimeoutSeconds(60);
        row.setExecutionTimeoutSeconds(300);
        row.setMaxConcurrency(4);
        row.setTemperature(0.7);
        row.setEnabled(true);
        row.setVisibleToUsers(true);
        row.setSupportsVision(false);
        row.setVersion(2);

        // Null patch / not found / version conflict
        assertThatThrownBy(() -> service.update(admin, "llmprof_1", null))
                .isInstanceOf(DomainException.class).hasMessage("llm_model_profile_invalid");
        ModelProfileUpdatePatch namePatch = patchOf(Map.of("name", "New", "expected_version", 99));
        when(profileMapper.selectActiveByIdForUpdate("missing")).thenReturn(null);
        assertThatThrownBy(() -> service.update(admin, "missing", namePatch))
                .isInstanceOf(DomainException.class).hasMessage("model_profile_not_found");

        when(profileMapper.selectActiveByIdForUpdate("llmprof_1")).thenReturn(row);
        assertThatThrownBy(() -> service.update(admin, "llmprof_1", namePatch))
                .isInstanceOf(DomainException.class).hasMessage("model_profile_version_conflict");

        // Conflict when disabling default model
        LlmDefaultModelProfileEntity defRow = new LlmDefaultModelProfileEntity();
        defRow.setModelProfileId("llmprof_1");
        when(defaultMapper.selectForUpdate()).thenReturn(defRow);
        ModelProfileUpdatePatch disablePatch = patchOf(Map.of("enabled", false));
        assertThatThrownBy(() -> service.update(admin, "llmprof_1", disablePatch))
                .isInstanceOf(DomainException.class).hasMessage("model_profile_in_use_as_default");

        // Conflict when disabling compression model
        when(defaultMapper.selectForUpdate()).thenReturn(null);
        LlmCurrentCompressionPolicyEntity curPol = new LlmCurrentCompressionPolicyEntity();
        curPol.setPolicyVersionId("cmpol_1");
        when(currentPolicyMapper.selectForUpdate()).thenReturn(curPol);
        LlmCompressionPolicyVersionEntity polVer = new LlmCompressionPolicyVersionEntity();
        polVer.setId("cmpol_1");
        polVer.setCompressionModelProfileId("llmprof_1");
        when(policyVersionMapper.selectById("cmpol_1")).thenReturn(polVer);
        assertThatThrownBy(() -> service.update(admin, "llmprof_1", disablePatch))
                .isInstanceOf(DomainException.class).hasMessage("model_profile_in_use_by_compression_policy");

        // Successful full update + API key rotation
        when(currentPolicyMapper.selectForUpdate()).thenReturn(null);
        ModelProfileUpdatePatch fullPatch = patchOf(Map.of(
                "name", "GPT-4o Updated",
                "api_key", "sk-new-secret-key-123456",
                "supports_vision", true,
                "expected_version", 2));
        ModelProfileResponse updated = service.update(admin, "llmprof_1", fullPatch);
        assertThat(updated.name()).isEqualTo("GPT-4o Updated");
        assertThat(updated.version()).isEqualTo(3);
        assertThat(row.getApiKeyCiphertext()).isNotNull();
        verify(profileMapper).updateById(row);

        // Verify resolveRuntimeCredentials unwraps rotated key
        when(profileMapper.selectById("llmprof_1")).thenReturn(row);
        assertThat(service.resolveRuntimeCredentials("llmprof_1").apiKey()).isEqualTo("sk-new-secret-key-123456");
    }
}
