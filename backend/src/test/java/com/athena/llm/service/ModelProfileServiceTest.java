package com.athena.llm.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.llm.LlmPostgresTestSupport;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ModelProfileServiceTest {

    @Test
    void createSealsApiKeyAndResolvesRuntimeCredentials() throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_prof_create",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, now);

                    LlmProviderResponse provider =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "OpenAI Main",
                                    "https://api.openai.com/v1",
                                    "sk-super-secret-key");
                    LlmProviderEntity savedProvider = ctx.providerMapper().selectById(provider.id());
                    assertNotNull(savedProvider);
                    assertNotNull(savedProvider.getApiKeyCiphertext());
                    assertNotNull(savedProvider.getApiKeyNonce());
                    assertEquals(1, savedProvider.getApiKeyEncryptionKeyVersion());

                    ModelProfileCreateRequest req =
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
                                    0.3,
                                    true,
                                    "通用旗舰",
                                    "适合复杂推理",
                                    true);

                    ModelProfileResponse resp = ctx.modelProfileService().create(admin, req);
                    assertEquals("GPT-4o", resp.name());
                    assertEquals(LlmProtocol.CHAT_COMPLETIONS, resp.protocol());
                    assertEquals(provider.id(), resp.providerId());

                    LlmModelProfileVersionEntity saved = ctx.profileMapper().selectById(resp.id());
                    assertNotNull(saved);

                    RuntimeModelProfile runtime =
                            ctx.modelProfileService().resolveRuntimeCredentials(saved.getId());
                    assertEquals("sk-super-secret-key", runtime.apiKey());
                    assertEquals("gpt-4o", runtime.model());

                    ModelSnapshot snapshot =
                            ctx.modelProfileService().buildModelSnapshot(saved.getId());
                    assertEquals(saved.getId(), snapshot.id());
                    assertEquals("通用旗舰", snapshot.scenarioLabel());
                    assertTrue(snapshot.supportsVision());
                });
    }

    @Test
    void patchWithoutApiKeyOrNullApiKeyPreservesOriginalCiphertext() throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_prof_patch_keep",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, now);

                    LlmProviderResponse provider =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "OpenAI Patch",
                                    "https://api.openai.com/v1",
                                    "sk-original");
                    ModelProfileResponse created =
                            ctx.modelProfileService()
                                    .create(
                                            admin,
                                            new ModelProfileCreateRequest(
                                                    provider.id(),
                                                    "OldName",
                                                    "chat_completions",
                                                    "gpt-4o",
                                                    128_000,
                                                    TokenizerEncoding.O200K_BASE,
                                                    true,
                                                    true,
                                                    false,
                                                    4096,
                                                    60,
                                                    300,
                                                    4,
                                                    null,
                                                    null,
                                                    true,
                                                    null,
                                                    null,
                                                    false));
                    LlmProviderEntity beforeProvider = ctx.providerMapper().selectById(provider.id());
                    byte[] origCiphertext = beforeProvider.getApiKeyCiphertext().clone();
                    byte[] origNonce = beforeProvider.getApiKeyNonce().clone();

                    LlmProviderUpdatePatch providerPatch =
                            LlmProviderUpdatePatch.fromJsonNode(
                                    JacksonConfig.sharedJsonMapper()
                                            .readTree("{\"name\":\"RenamedProvider\",\"api_key\":null}"));
                    ctx.providerService().updateProvider(admin, provider.id(), providerPatch);

                    ModelProfileUpdatePatch patch =
                            ModelProfileUpdatePatch.fromJsonNode(
                                    JacksonConfig.sharedJsonMapper()
                                            .readTree("{\"name\":\"NewName\"}"));
                    ModelProfileResponse updated =
                            ctx.modelProfileService().update(admin, created.id(), patch);
                    assertEquals("NewName", updated.name());
                    assertEquals(2, updated.version());

                    LlmProviderEntity afterProvider = ctx.providerMapper().selectById(provider.id());
                    assertArrayEquals(origCiphertext, afterProvider.getApiKeyCiphertext());
                    assertArrayEquals(origNonce, afterProvider.getApiKeyNonce());
                    assertEquals(
                            "sk-original",
                            ctx.modelProfileService()
                                    .resolveRuntimeCredentials(created.id())
                                    .apiKey());
                });
    }

    @Test
    void listUserCatalogReturnsSanitizedModelsAndDeleteRejectsDefault() throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_prof_catalog_def",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, now);

                    LlmProviderResponse provider =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "OpenAI Catalog",
                                    "https://api.openai.com/v1",
                                    "sk-visible-secret");

                    ModelProfileResponse visible =
                            ctx.modelProfileService()
                                    .create(
                                            admin,
                                            new ModelProfileCreateRequest(
                                                    provider.id(),
                                                    "推理模型",
                                                    "chat_completions",
                                                    "gpt-4o",
                                                    128_000,
                                                    TokenizerEncoding.O200K_BASE,
                                                    true,
                                                    true,
                                                    false,
                                                    4096,
                                                    60,
                                                    300,
                                                    4,
                                                    null,
                                                    null,
                                                    true,
                                                    "深度推理",
                                                    "擅长分析",
                                                    true));
                    ctx.modelProfileService()
                            .create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            provider.id(),
                                            "隐藏模型",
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
                                            null,
                                            false,
                                            null,
                                            null,
                                            false));
                    ctx.modelProfileService().setDefault(admin, visible.id());

                    UserModelCatalogResponse catalog = ctx.modelProfileService().listUserCatalog();
                    assertEquals(visible.id(), catalog.defaultModelId());
                    assertEquals(1, catalog.items().size());
                    assertTrue(catalog.items().get(0).isDefault());
                    assertEquals("深度推理", catalog.items().get(0).scenarioLabel());
                    assertFalse(catalog.items().get(0).toString().contains("api_key"));

                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () -> ctx.modelProfileService().delete(admin, visible.id()));
                    assertEquals(HttpStatus.CONFLICT, ex.getStatus());
                    assertEquals("model_profile_in_use_as_default", ex.getCode());
                });
    }
}
