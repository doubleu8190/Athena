package com.athena.llm.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.LlmPostgresTestSupport;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProviderSyncStatus;
import com.athena.llm.enums.LlmSyncSource;
import com.athena.llm.enums.LlmSyncStatus;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderCreateResponse;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderSyncSummary;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class LlmProviderServiceTest {

    @Test
    void createWithAutoSyncIncrementalUpsertCascadeAndReferenceGuards() throws Exception {
        AtomicInteger catalogStatus = new AtomicInteger(200);
        String longName = "M".repeat(150);
        AtomicReference<String> catalogBody = new AtomicReference<>(
                """
                {"object":"list","data":[{"id":"gpt-alpha","name":"%s"},{"id":"gpt-beta"}]}
                """.formatted(longName));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> sendJson(exchange, catalogStatus.get(), catalogBody.get()));
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";

        try {
            LlmPostgresTestSupport.withIsolatedSchema("llm_prov_svc", ctx -> {
                AuthContext admin = LlmPostgresTestSupport.seedUserWithActiveSession(
                        ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, ctx.clock().instant());

                // 1. 非法驱动返回 422 llm_provider_driver_invalid
                DomainException badDriverEx = assertThrows(
                        DomainException.class,
                        () -> ctx.providerService().createProvider(
                                admin,
                                new LlmProviderCreateRequest(
                                        "Bad", "no_such_driver", "sk-1", baseUrl, null, false)));
                assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, badDriverEx.getStatus());
                assertEquals("llm_provider_driver_invalid", badDriverEx.getCode());

                // 2. 注册并自动同步（新增模型默认停用、不可见、名称截断 120 字符、回填 8 项安全默认值）
                LlmProviderCreateResponse created = ctx.providerService().createProvider(
                        admin,
                        new LlmProviderCreateRequest(
                                "Local OpenAI", StandardOpenAiDriver.DRIVER_KEY, "sk-orig",
                                baseUrl, null, true));
                LlmProviderResponse provider = created.provider();
                assertNotNull(created.syncSummary());
                assertEquals(LlmProviderSyncStatus.SUCCESS, created.syncSummary().status());
                assertEquals(2, created.syncSummary().addedCount());

                List<LlmModelProfileVersionEntity> synced =
                        ctx.profileMapper().selectActiveByProviderId(provider.id());
                assertEquals(2, synced.size());
                LlmModelProfileVersionEntity alpha = synced.stream()
                        .filter(m -> "gpt-alpha".equals(m.getModel())).findFirst().orElseThrow();
                assertFalse(alpha.getEnabled());
                assertFalse(alpha.getVisibleToUsers());
                assertEquals(120, alpha.getName().length());
                assertEquals(LlmSyncSource.SYNCED, alpha.getSyncSource());
                assertEquals(LlmSyncStatus.ACTIVE, alpha.getSyncStatus());
                assertEquals(128_000, alpha.getContextWindowTokens());
                assertEquals(8_192, alpha.getMaxOutputTokens());
                assertEquals(120, alpha.getRequestTimeoutSeconds());
                assertEquals(300, alpha.getExecutionTimeoutSeconds());
                assertEquals(4, alpha.getMaxConcurrency());
                assertTrue(alpha.getSupportsStream());
                assertTrue(alpha.getSupportsTools());
                assertEquals(TokenizerEncoding.O200K_BASE, alpha.getTokenizerEncoding());

                // 3. 人工修改 alpha 后再次同步：保留人工配置、缺失模型标记 missing_upstream
                ctx.modelProfileService().update(
                        admin,
                        alpha.getId(),
                        new ModelProfileUpdatePatch(
                                alpha.getVersion(),
                                Set.of("name", "enabled", "temperature"),
                                "Alpha Custom",
                                null, null, null, null, null, null, null, null, null, null, null, null,
                                0.3,
                                true,
                                null, null, null, null));
                catalogBody.set("""
                        {"object":"list","data":[{"id":"gpt-alpha"}]}
                        """);
                LlmProviderSyncSummary missingSummary =
                        ctx.providerService().syncProviderModels(admin, provider.id());
                assertEquals(1, missingSummary.updatedCount());
                assertEquals(1, missingSummary.missingCount());

                LlmModelProfileVersionEntity alphaAfter = ctx.profileMapper().selectById(alpha.getId());
                assertEquals("Alpha Custom", alphaAfter.getName());
                assertTrue(alphaAfter.getEnabled());
                assertEquals(0.3, alphaAfter.getTemperature());
                LlmModelProfileVersionEntity betaAfter = ctx.profileMapper()
                        .selectActiveByProviderId(provider.id()).stream()
                        .filter(m -> "gpt-beta".equals(m.getModel())).findFirst().orElseThrow();
                assertEquals(LlmSyncStatus.MISSING_UPSTREAM, betaAfter.getSyncStatus());

                // 4. 上游重新返回 beta 后自动恢复 active
                catalogBody.set("""
                        {"object":"list","data":[{"id":"gpt-alpha"},{"id":"gpt-beta"}]}
                        """);
                ctx.providerService().syncProviderModels(admin, provider.id());
                assertEquals(LlmSyncStatus.ACTIVE,
                        ctx.profileMapper().selectById(betaAfter.getId()).getSyncStatus());

                // 5. PATCH 乐观锁冲突 & base_url 级联更新 & 留空 api_key 保留原密文
                DomainException versionConflict = assertThrows(
                        DomainException.class,
                        () -> ctx.providerService().updateProvider(
                                admin,
                                provider.id(),
                                new LlmProviderUpdatePatch(999, Set.of("name"), "Rename", null, null, null)));
                assertEquals(HttpStatus.CONFLICT, versionConflict.getStatus());
                assertEquals("llm_provider_version_conflict", versionConflict.getCode());

                String newBaseUrl = "https://updated.example.com/v1";
                ctx.providerService().updateProvider(
                        admin,
                        provider.id(),
                        new LlmProviderUpdatePatch(
                                provider.version(), Set.of("base_url"), null, newBaseUrl, null, null));
                RuntimeModelProfile runtime = ctx.modelProfileService().resolveRuntimeCredentials(alpha.getId());
                assertEquals(newBaseUrl, runtime.baseUrl());
                assertEquals("sk-orig", runtime.apiKey());

                // 6. 停用/删除引用保护（默认模型 -> 压缩策略 -> 活跃子智能体）
                ctx.modelProfileService().setDefault(admin, alpha.getId());
                DomainException defGuard = assertThrows(
                        DomainException.class,
                        () -> ctx.providerService().setProviderEnabled(admin, provider.id(), false));
                assertEquals("llm_provider_in_use_by_default_model", defGuard.getCode());

                ModelProfileResponse manualOther = ctx.modelProfileService().create(
                        admin,
                        new ModelProfileCreateRequest(
                                provider.id(), "Manual", "chat_completions", "gpt-manual",
                                64_000, TokenizerEncoding.O200K_BASE, true, true, false,
                                2_048, 60, 120, 2, null, null, true, null, null, false));
                ctx.modelProfileService().setCompressionPolicy(
                        admin, new CompressionPolicyRequest(manualOther.id(), null, null, null, null, null, null, null));

                LlmProviderResponse p2 = LlmPostgresTestSupport.createOpenAiProvider(
                        ctx, admin, "Backup", "https://backup.example.com/v1", "sk-bak");
                ModelProfileResponse p2Model = ctx.modelProfileService().create(
                        admin,
                        new ModelProfileCreateRequest(
                                p2.id(), "BackupModel", "chat_completions", "gpt-bak",
                                64_000, TokenizerEncoding.O200K_BASE, true, true, false,
                                2_048, 60, 120, 2, null, null, true, null, null, false));
                ctx.modelProfileService().setDefault(admin, p2Model.id());

                DomainException compGuard = assertThrows(
                        DomainException.class,
                        () -> ctx.providerService().setProviderEnabled(admin, provider.id(), false));
                assertEquals("llm_provider_in_use_by_compression_policy", compGuard.getCode());

                ctx.modelProfileService().setCompressionPolicy(
                        admin, new CompressionPolicyRequest(p2Model.id(), null, null, null, null, null, null, null));
                LlmPostgresTestSupport.seedSubagentReferencingModel(
                        ctx.jdbc(), "sub_ref_1", alpha.getId(), ctx.clock().instant());
                DomainException subGuard = assertThrows(
                        DomainException.class,
                        () -> ctx.providerService().deleteProvider(admin, provider.id()));
                assertEquals("llm_provider_in_use_by_subagent", subGuard.getCode());

                ctx.jdbc().update("DELETE FROM subagents WHERE id = 'sub_ref_1'");
                ctx.providerService().deleteProvider(admin, provider.id());
                assertNull(ctx.providerMapper().selectActiveById(provider.id()));
                assertTrue(ctx.profileMapper().selectActiveByProviderId(provider.id()).isEmpty());

                // 7. 自动同步遇 404 容错：供应商仍创建成功且返回 llm_provider_catalog_unsupported
                catalogStatus.set(404);
                catalogBody.set("{\"error\":\"not_found\"}");
                LlmProviderCreateResponse unsupportedCreated = ctx.providerService().createProvider(
                        admin,
                        new LlmProviderCreateRequest(
                                "NoCatalog", StandardOpenAiDriver.DRIVER_KEY, "sk-nc",
                                baseUrl, null, true));
                assertNotNull(unsupportedCreated.provider().id());
                assertEquals(LlmProviderSyncStatus.FAILED, unsupportedCreated.syncSummary().status());
                assertEquals("llm_provider_catalog_unsupported", unsupportedCreated.syncSummary().error());
            });
        } finally {
            server.stop(0);
        }
    }

    private static void sendJson(
            com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
