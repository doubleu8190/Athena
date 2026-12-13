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
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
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

                    ModelProfileResponse resp = ctx.modelProfileService().create(admin, req);
                    assertEquals("GPT-4o", resp.name());
                    assertEquals(LlmProtocol.CHAT_COMPLETIONS, resp.protocol());

                    LlmModelProfileVersionEntity saved = ctx.profileMapper().selectById(resp.id());
                    assertNotNull(saved);
                    assertNotNull(saved.getApiKeyCiphertext());
                    assertNotNull(saved.getApiKeyNonce());
                    assertEquals(1, saved.getApiKeyEncryptionKeyVersion());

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

                    ModelProfileResponse created =
                            ctx.modelProfileService()
                                    .create(
                                            admin,
                                            new ModelProfileCreateRequest(
                                                    "OldName",
                                                    "https://api.openai.com/v1",
                                                    "gpt-4o",
                                                    "sk-original",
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
                                                    true,
                                                    null,
                                                    null,
                                                    false));
                    LlmModelProfileVersionEntity before =
                            ctx.profileMapper().selectById(created.id());
                    byte[] origCiphertext = before.getApiKeyCiphertext().clone();
                    byte[] origNonce = before.getApiKeyNonce().clone();

                    ModelProfileUpdatePatch patch =
                            ModelProfileUpdatePatch.fromJsonNode(
                                    JacksonConfig.sharedJsonMapper()
                                            .readTree("{\"name\":\"NewName\",\"api_key\":null}"));

                    ModelProfileResponse updated =
                            ctx.modelProfileService().update(admin, created.id(), patch);
                    assertEquals("NewName", updated.name());
                    assertEquals(2, updated.version());

                    LlmModelProfileVersionEntity after =
                            ctx.profileMapper().selectById(created.id());
                    assertArrayEquals(origCiphertext, after.getApiKeyCiphertext());
                    assertArrayEquals(origNonce, after.getApiKeyNonce());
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

                    ModelProfileResponse visible =
                            ctx.modelProfileService()
                                    .create(
                                            admin,
                                            new ModelProfileCreateRequest(
                                                    "推理模型",
                                                    "https://api.openai.com/v1",
                                                    "gpt-4o",
                                                    "sk-visible-secret",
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
                                                    true,
                                                    "深度推理",
                                                    "擅长分析",
                                                    true));
                    ctx.modelProfileService()
                            .create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            "隐藏模型",
                                            "https://api.openai.com/v1",
                                            "gpt-4o-mini",
                                            "sk-hidden-secret",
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
