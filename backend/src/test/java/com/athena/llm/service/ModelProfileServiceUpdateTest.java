package com.athena.llm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.LlmPostgresTestSupport;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class ModelProfileServiceUpdateTest {

    private static ModelProfileUpdatePatch patchOf(Map<String, Object> map) {
        return ModelProfileUpdatePatch.fromJsonNode(
                JacksonConfig.sharedJsonMapper().valueToTree(map));
    }

    @Test
    void update_andInitCipher_coverConflictsKeyRotationAndPreservationWithRealPg()
            throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_prof_upd",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "usr_1", "as_1", UserRole.SUPER_ADMIN, now);

                    // 校验空密钥配置构造器与自定义 LlmProperties 注入
                    LlmProviderDriverRegistry registry =
                            LlmGatewayTestFactory.createDriverRegistry(
                                    new OkHttpClient(), JacksonConfig.sharedJsonMapper());
                    LlmProviderService unconfiguredProviderService =
                            new LlmProviderService(
                                    ctx.providerMapper(),
                                    ctx.profileMapper(),
                                    registry,
                                    new SuperAdminSessionVerifier(
                                            ctx.authSessionMapper(), new com.athena.org.service.UserLookupService(ctx.userMapper()), ctx.clock()),
                                    McpProperties.defaults(),
                                    new DataSourceTransactionManager(ctx.jdbc().getDataSource()),
                                    ctx.clock());
                    assertThatThrownBy(
                                    () ->
                                            unconfiguredProviderService.createProvider(
                                                    admin,
                                                    new LlmProviderCreateRequest(
                                                            "NoKey",
                                                            StandardOpenAiDriver.DRIVER_KEY,
                                                            "sk-123",
                                                            "https://api.openai.com/v1",
                                                            null,
                                                            false)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_secret_key_missing");

                    ModelProfileService unconfigured =
                            new ModelProfileService(
                                    ctx.profileMapper(),
                                    ctx.providerMapper(),
                                    registry,
                                    ctx.defaultMapper(),
                                    ctx.policyVersionMapper(),
                                    ctx.currentPolicyMapper(),
                                    new SuperAdminSessionVerifier(
                                            ctx.authSessionMapper(), new com.athena.org.service.UserLookupService(ctx.userMapper()), ctx.clock()),
                                    McpProperties.defaults(),
                                    LlmProperties.defaults(),
                                    ctx.clock());
                    assertThat(unconfigured.getLlmProperties()).isNotNull();

                    LlmProviderResponse provider =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "OpenAI Main",
                                    "https://api.openai.com/v1",
                                    "sk-initial-key");

                    ModelProfileService service = ctx.modelProfileService();
                    ModelProfileResponse p1 =
                            service.create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            provider.id(),
                                            "GPT-4o",
                                            "chat_completions",
                                            "gpt-4o",
                                            128_000,
                                            TokenizerEncoding.O200K_BASE,
                                            true,
                                            true,
                                            true,
                                            4096,
                                            60,
                                            300,
                                            4,
                                            null,
                                            0.7,
                                            true,
                                            "Report",
                                            "Reports",
                                            false));
                    ModelProfileResponse p2 =
                            service.create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            provider.id(),
                                            "Backup",
                                            "chat_completions",
                                            "gpt-4o-mini",
                                            64_000,
                                            TokenizerEncoding.O200K_BASE,
                                            true,
                                            true,
                                            false,
                                            2048,
                                            60,
                                            300,
                                            4,
                                            null,
                                            0.3,
                                            true,
                                            null,
                                            null,
                                            false));

                    // 空 patch、不存在 ID、乐观锁版本冲突
                    assertThatThrownBy(() -> service.update(admin, p1.id(), null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_model_profile_invalid");
                    ModelProfileUpdatePatch namePatch =
                            patchOf(Map.of("name", "New", "expected_version", 99));
                    assertThatThrownBy(() -> service.update(admin, "missing", namePatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_not_found");
                    assertThatThrownBy(() -> service.update(admin, p1.id(), namePatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_version_conflict");

                    // 设为默认模型后禁止通过 PATCH 禁用
                    service.setDefault(admin, p1.id());
                    ModelProfileUpdatePatch disablePatch = patchOf(Map.of("enabled", false));
                    assertThatThrownBy(() -> service.update(admin, p1.id(), disablePatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_in_use_as_default");

                    // 切换默认至 p2 并将 p1 设为压缩模型后，禁止通过 PATCH 禁用
                    service.setDefault(admin, p2.id());
                    service.setCompressionPolicy(
                            admin,
                            new CompressionPolicyRequest(
                                    p1.id(), 48_000L, 0.25, 20_000L, 0.08, 4_000L));
                    assertThatThrownBy(() -> service.update(admin, p1.id(), disablePatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_in_use_by_compression_policy");

                    // 解除引用后成功更新并轮换供应商 API Key
                    service.setCompressionPolicy(
                            admin,
                            new CompressionPolicyRequest(
                                    p2.id(), 48_000L, 0.25, 20_000L, 0.08, 4_000L));
                    ctx.providerService()
                            .updateProvider(
                                    admin,
                                    provider.id(),
                                    LlmProviderUpdatePatch.fromJsonNode(
                                            JacksonConfig.sharedJsonMapper()
                                                    .valueToTree(
                                                            Map.of(
                                                                    "api_key",
                                                                    "sk-new-secret-key-123456"))));
                    ModelProfileUpdatePatch fullPatch =
                            patchOf(
                                    Map.of(
                                            "name",
                                            "GPT-4o Updated",
                                            "supports_vision",
                                            true,
                                            "expected_version",
                                            1));
                    ModelProfileResponse updated = service.update(admin, p1.id(), fullPatch);
                    assertThat(updated.name()).isEqualTo("GPT-4o Updated");
                    assertThat(updated.version()).isEqualTo(2);
                    assertThat(updated.supportsVision()).isTrue();

                    LlmProviderEntity savedProvider = ctx.providerMapper().selectById(provider.id());
                    assertThat(savedProvider.getApiKeyCiphertext()).isNotNull();
                    assertThat(service.resolveRuntimeCredentials(p1.id()).apiKey())
                            .isEqualTo("sk-new-secret-key-123456");

                    // PATCH 显式清空 temperature、scenario_label 和 scenario_description 后必须真实落库 NULL
                    Map<String, Object> clearMap = new LinkedHashMap<>();
                    clearMap.put("temperature", null);
                    clearMap.put("scenario_label", null);
                    clearMap.put("scenario_description", null);
                    clearMap.put("max_rpm", 120);
                    clearMap.put("expected_version", 2);
                    ModelProfileResponse cleared =
                            service.update(admin, p1.id(), patchOf(clearMap));
                    assertThat(cleared.version()).isEqualTo(3);
                    assertThat(cleared.temperature()).isNull();
                    assertThat(cleared.scenarioLabel()).isNull();
                    assertThat(cleared.scenarioDescription()).isNull();
                    assertThat(cleared.maxRpm()).isEqualTo(120);

                    LlmModelProfileVersionEntity reloaded = ctx.profileMapper().selectById(p1.id());
                    assertThat(reloaded.getTemperature()).isNull();
                    assertThat(reloaded.getScenarioLabel()).isNull();
                    assertThat(reloaded.getScenarioDescription()).isNull();
                    assertThat(reloaded.getMaxRpm()).isEqualTo(120);
                    assertThat(service.resolveRuntimeCredentials(p1.id()).temperature()).isNull();
                    assertThat(service.resolveRuntimeCredentials(p1.id()).maxRpm()).isEqualTo(120);

                    // PATCH 显式置 max_rpm 为 null 必须真实落库 NULL
                    Map<String, Object> clearRpmMap = new LinkedHashMap<>();
                    clearRpmMap.put("max_rpm", null);
                    clearRpmMap.put("expected_version", 3);
                    ModelProfileResponse clearedRpm =
                            service.update(admin, p1.id(), patchOf(clearRpmMap));
                    assertThat(clearedRpm.version()).isEqualTo(4);
                    assertThat(clearedRpm.maxRpm()).isNull();
                    assertThat(ctx.profileMapper().selectById(p1.id()).getMaxRpm()).isNull();
                    assertThat(service.resolveRuntimeCredentials(p1.id()).maxRpm()).isNull();

                    // max_rpm 越界（0 或 100001）必须返回 llm_model_profile_invalid
                    assertThatThrownBy(() -> service.update(admin, p1.id(), patchOf(Map.of("max_rpm", 0))))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_model_profile_invalid");
                    assertThatThrownBy(() -> service.update(admin, p1.id(), patchOf(Map.of("max_rpm", 100_001))))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_model_profile_invalid");

                    // 创建带合法 max_rpm 的配置
                    ModelProfileResponse pWithRpm =
                            service.create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            provider.id(),
                                            "GPT-4o-RPM",
                                            "chat_completions",
                                            "gpt-4o-rpm",
                                            128_000,
                                            TokenizerEncoding.O200K_BASE,
                                            true,
                                            true,
                                            false,
                                            4096,
                                            60,
                                            300,
                                            4,
                                            60,
                                            0.5,
                                            true,
                                            null,
                                            null,
                                            false));
                    assertThat(pWithRpm.maxRpm()).isEqualTo(60);
                    assertThat(service.resolveRuntimeCredentials(pWithRpm.id()).maxRpm()).isEqualTo(60);
                });
    }
}
