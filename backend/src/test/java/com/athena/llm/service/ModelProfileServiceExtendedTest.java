package com.athena.llm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.llm.LlmPostgresTestSupport;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ModelProfileServiceExtendedTest {

    @Test
    void lifecycleGuardsCompressionPolicyAndCredentialsWithRealPg() throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_prof_ext",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "u_admin", "ses_1", UserRole.SUPER_ADMIN, now);
                    AuthContext member =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "u_member", "ses_2", UserRole.MEMBER, now);
                    ModelProfileService service = ctx.modelProfileService();

                    // 非超管禁止访问管理接口
                    assertThatThrownBy(() -> service.listWithDefault(member, null, null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_model_profile_forbidden");

                    LlmProviderResponse prov1 =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "OpenAI Provider",
                                    "https://api.openai.com/v1",
                                    "sk-secret-123");
                    LlmProviderResponse prov2 =
                            LlmPostgresTestSupport.createOpenAiProvider(
                                    ctx,
                                    admin,
                                    "Alt Provider",
                                    "https://api.example.com/v1",
                                    "sk-initial-key");

                    ModelProfileResponse p1 =
                            service.create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            prov1.id(),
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
                                            "General",
                                            "Daily tasks",
                                            true));
                    ModelProfileResponse p2 =
                            service.create(
                                    admin,
                                    new ModelProfileCreateRequest(
                                            prov2.id(),
                                            "Claude",
                                            "chat_completions",
                                            "claude-3",
                                            200_000,
                                            TokenizerEncoding.CL100K_BASE,
                                            true,
                                            true,
                                            true,
                                            4096,
                                            60,
                                            300,
                                            4,
                                            null,
                                            0.5,
                                            true,
                                            "Coding",
                                            "Code tasks",
                                            false));

                    // 未配置压缩策略时返回空响应
                    assertThat(service.getCompressionPolicy(admin).compressionModelProfileId())
                            .isNull();
                    assertThat(service.getCurrentCompressionPolicyEntity()).isNull();
                    assertThat(service.getCompressionPolicyEntity(null)).isNull();

                    // 设置默认模型与列表验证
                    service.setDefault(admin, p1.id());
                    ModelProfileListResponse adminList = service.listWithDefault(admin, null, null);
                    assertThat(adminList.defaultProfileId()).isEqualTo(p1.id());
                    assertThat(adminList.items()).hasSize(2);

                    UserModelCatalogResponse catalog = service.listUserCatalog();
                    assertThat(catalog.defaultModelId()).isEqualTo(p1.id());
                    assertThat(catalog.items())
                            .anySatisfy(
                                    item -> {
                                        assertThat(item.id()).isEqualTo(p1.id());
                                        assertThat(item.isDefault()).isTrue();
                                    });

                    // 默认模型禁止停用
                    assertThatThrownBy(() -> service.setEnabled(admin, p1.id(), false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_in_use_as_default")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    // 设置压缩策略后禁止停用压缩模型
                    CompressionPolicyResponse pol =
                            service.setCompressionPolicy(
                                    admin,
                                    new CompressionPolicyRequest(
                                            p2.id(), 10_000L, 0.3, 4_000L, 0.2, 2_000L));
                    assertThat(pol.compressionModelProfileId()).isEqualTo(p2.id());
                    assertThat(service.getCompressionPolicy(admin).id()).isEqualTo(pol.id());
                    assertThat(service.getCompressionPolicyEntity(pol.id())).isNotNull();

                    assertThatThrownBy(() -> service.setEnabled(admin, p2.id(), false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_in_use_by_compression_policy");

                    // 切换压缩策略至 p1 后，为 p2 绑定子智能体引用并验证删除保护
                    service.setCompressionPolicy(
                            admin,
                            new CompressionPolicyRequest(
                                    p1.id(), 12_000L, 0.3, 4_000L, 0.2, 2_000L));
                    LlmPostgresTestSupport.seedSubagentReferencingModel(
                            ctx.jdbc(), "sub_1", p2.id(), now);
                    assertThatThrownBy(() -> service.delete(admin, p2.id()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_in_use_by_subagent");

                    // 移除子智能体引用后，停用、拒绝设为默认、再启用、版本冲突、密钥轮换与软删除
                    ctx.jdbc().update("DELETE FROM subagents WHERE id = 'sub_1'");
                    ModelProfileResponse disabled = service.setEnabled(admin, p2.id(), false);
                    assertThat(disabled.enabled()).isFalse();
                    assertThatThrownBy(() -> service.setDefault(admin, p2.id()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("llm_model_profile_not_found");

                    service.setEnabled(admin, p2.id(), true);
                    var mapper = JacksonConfig.sharedJsonMapper();
                    ModelProfileUpdatePatch conflictPatch =
                            ModelProfileUpdatePatch.fromJsonNode(
                                    mapper.valueToTree(
                                            Map.of("expected_version", 99, "name", "Other")));
                    assertThatThrownBy(() -> service.update(admin, p2.id(), conflictPatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_version_conflict");

                    ctx.providerService()
                            .updateProvider(
                                    admin,
                                    prov2.id(),
                                    LlmProviderUpdatePatch.fromJsonNode(
                                            mapper.valueToTree(
                                                    Map.of("api_key", "sk-rotated-key"))));
                    ModelProfileUpdatePatch okPatch =
                            ModelProfileUpdatePatch.fromJsonNode(
                                    mapper.valueToTree(
                                            Map.of(
                                                    "expected_version",
                                                    3,
                                                    "name",
                                                    "Claude Updated")));
                    ModelProfileResponse updated = service.update(admin, p2.id(), okPatch);
                    assertThat(updated.name()).isEqualTo("Claude Updated");
                    assertThat(updated.version()).isEqualTo(4);
                    assertThat(service.resolveRuntimeCredentials(p2.id()).apiKey())
                            .isEqualTo("sk-rotated-key");

                    // buildModelSnapshot(null) 自动取默认模型
                    ModelSnapshot snap = service.buildModelSnapshot(null);
                    assertThat(snap.id()).isEqualTo(p1.id());
                    RuntimeModelProfile runtime = service.resolveRuntimeCredentials(p1.id());
                    assertThat(runtime.apiKey()).isEqualTo("sk-secret-123");

                    // 软删除未被引用的 p2
                    service.delete(admin, p2.id());
                    LlmModelProfileVersionEntity deletedRow =
                            ctx.profileMapper().selectById(p2.id());
                    assertThat(deletedRow.getDeletedAt()).isEqualTo(now);
                    assertThat(deletedRow.getEnabled()).isFalse();
                });
    }
}
