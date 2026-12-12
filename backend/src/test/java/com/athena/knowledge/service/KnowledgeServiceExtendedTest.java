package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBasePatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.project.service.ProjectService;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class KnowledgeServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private KnowledgeBaseMapper baseMapper;
    private KnowledgeJobMapper jobMapper;
    private ProjectKnowledgeBaseMapper projectKnowledgeMapper;
    private AccessPolicyService accessPolicyService;
    private ProjectService projectService;
    private KnowledgeService service;

    @BeforeEach
    void setUp() {
        baseMapper = mock(KnowledgeBaseMapper.class);
        jobMapper = mock(KnowledgeJobMapper.class);
        projectKnowledgeMapper = mock(ProjectKnowledgeBaseMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        projectService = mock(ProjectService.class);
        service = new KnowledgeService(
                baseMapper,
                jobMapper,
                projectKnowledgeMapper,
                accessPolicyService,
                projectService,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static KnowledgeBaseEntity kb(String id, String ownerId, String name, String scope, String deptId) {
        KnowledgeBaseEntity e = new KnowledgeBaseEntity();
        e.setId(id);
        e.setOwnerId(ownerId);
        e.setName(name);
        e.setDescription("Desc");
        e.setVisibilityScope(VisibilityScope.fromValue(scope));
        e.setOwnerDepartmentId(deptId);
        e.setCreatedAt(NOW);
        e.setUpdatedAt(NOW);
        return e;
    }

    @Test
    void createListGetUpdateAndDeleteBase() {
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.KNOWLEDGE_BASE), any(), any(), any(), eq(true), any(), eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(
                        VisibilityScope.DEPARTMENT, "dept_1",
                        List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_1", true))));
        when(accessPolicyService.replaceResourceGrants(eq(ResourceType.KNOWLEDGE_BASE), any(), any())).thenReturn(List.of());

        KnowledgeBaseRequest req = new KnowledgeBaseRequest(
                "Engineering Docs", "Internal wiki", VisibilityScope.DEPARTMENT, "dept_1",
                List.of(new VisibilityGrantRequest(GrantTargetType.DEPARTMENT, "dept_1", true)));
        KnowledgeBaseResponse created = service.createBase("u1", req);
        assertThat(created.name()).isEqualTo("Engineering Docs");
        verify(baseMapper).insert(any(KnowledgeBaseEntity.class));

        // listBases
        assertThatThrownBy(() -> service.listBases("u1", 0, 10, null, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");

        KnowledgeBaseEntity b1 = kb("kb_1", "u1", "Engineering Docs", "department", "dept_1");
        when(baseMapper.selectList(any())).thenReturn(List.of(b1));
        when(accessPolicyService.filterReadableTargets(eq("u1"), eq(ResourceType.KNOWLEDGE_BASE), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.KNOWLEDGE_BASE, "kb_1", VisibilityScope.DEPARTMENT, "u1", "dept_1")));
        when(accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, List.of("kb_1"))).thenReturn(Map.of());

        KnowledgeBaseListResponse list = service.listBases("u1", 1, 10, "department", "dept_1");
        assertThat(list.items()).hasSize(1);

        // getBase
        when(baseMapper.selectOne(any())).thenReturn(b1);
        when(accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, "kb_1")).thenReturn(List.of());
        assertThat(service.getBase("u1", "kb_1").id()).isEqualTo("kb_1");

        // updateBase: empty patch & null scope validation
        KnowledgeBasePatchRequest emptyPatch = new KnowledgeBasePatchRequest();
        assertThatThrownBy(() -> service.updateBase("u1", "kb_1", emptyPatch))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_base_patch_empty");

        KnowledgeBasePatchRequest nullScopePatch = new KnowledgeBasePatchRequest();
        nullScopePatch.setVisibilityScope(null);
        assertThatThrownBy(() -> service.updateBase("u1", "kb_1", nullScopePatch))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_scope_invalid");

        // updateBase name only
        KnowledgeBasePatchRequest namePatch = new KnowledgeBasePatchRequest();
        namePatch.setName("Updated Name");
        namePatch.setDescription("Updated Desc");
        when(baseMapper.lockActiveById("kb_1")).thenReturn(b1);
        assertThat(service.updateBase("u1", "kb_1", namePatch).name()).isEqualTo("Updated Name");

        // updateBase visibility patch
        KnowledgeBasePatchRequest visPatch = new KnowledgeBasePatchRequest();
        visPatch.setVisibilityScope(VisibilityScope.COMPANY);
        visPatch.setOwnerDepartmentId(null);
        visPatch.setVisibilityGrants(List.of());
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.KNOWLEDGE_BASE), eq(VisibilityScope.COMPANY), any(), any(), eq(false), any(), eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        KnowledgeBaseResponse updatedVis = service.updateBase("u1", "kb_1", visPatch);
        assertThat(updatedVis.visibilityScope()).isEqualTo(VisibilityScope.COMPANY);

        // deleteBase
        service.deleteBase("u1", "kb_1");
        assertThat(b1.getDeletedAt()).isEqualTo(NOW);
        verify(jobMapper).insert(any(KnowledgeJobEntity.class));
    }

    @Test
    void projectBindings_andFilterReadableBaseIds() {
        KnowledgeBaseEntity b1 = kb("kb_1", "u1", "KB1", "personal", null);
        when(projectKnowledgeMapper.listProjectBases("u1", "proj_1")).thenReturn(List.of(b1));
        when(accessPolicyService.filterReadableTargets(eq("u1"), eq(ResourceType.KNOWLEDGE_BASE), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.KNOWLEDGE_BASE, "kb_1", VisibilityScope.PERSONAL, "u1", null)));
        when(accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, List.of("kb_1"))).thenReturn(Map.of());

        assertThat(service.listProjectBases("u1", "proj_1")).hasSize(1);

        // bindProjectBase: idempotent existing, limit reached, success
        when(baseMapper.selectOne(any())).thenReturn(b1);
        when(projectKnowledgeMapper.existsBinding("proj_1", "kb_1")).thenReturn(1L);
        service.bindProjectBase("u1", "proj_1", "kb_1");
        verify(projectKnowledgeMapper, never()).insertBinding(any(), any(), any(), any());

        when(projectKnowledgeMapper.existsBinding("proj_1", "kb_1")).thenReturn(0L);
        when(projectKnowledgeMapper.countProjectBases("u1", "proj_1")).thenReturn((long) KnowledgeModels.MAX_PROJECT_KNOWLEDGE_BASES);
        assertThatThrownBy(() -> service.bindProjectBase("u1", "proj_1", "kb_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_knowledge_limit_reached")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        when(projectKnowledgeMapper.countProjectBases("u1", "proj_1")).thenReturn(1L);
        service.bindProjectBase("u1", "proj_1", "kb_1");
        verify(projectKnowledgeMapper).insertBinding("proj_1", "kb_1", "u1", NOW);

        service.unbindProjectBase("u1", "proj_1", "kb_1");
        verify(projectKnowledgeMapper).deleteBinding("u1", "proj_1", "kb_1");

        // filterReadableBaseIds
        when(baseMapper.selectList(any())).thenReturn(List.of(b1));
        Set<String> ids = service.filterReadableBaseIds("u1", List.of("kb_1"));
        assertThat(ids).containsExactly("kb_1");
        assertThat(service.filterReadableBaseIds("u1", List.of())).isEmpty();
    }

    @Test
    void blankVisibilityScopeAppliesCreateDefaultAndRejectsPatch() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                com.athena.config.JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(
                                com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);

        KnowledgeBaseRequest kbReq =
                mapper.readValue(
                        """
                        {"name":"My KB","visibility_scope":""}
                        """,
                        KnowledgeBaseRequest.class);
        assertThat(kbReq.visibilityScope()).isNull();
        assertThat(kbReq.resolvedScope()).isEqualTo(VisibilityScope.PERSONAL);

        KnowledgeBaseRequest fullWidthSpaceKbReq =
                mapper.readValue(
                        "{\"name\":\"My KB\",\"visibility_scope\":\"\u3000\"}",
                        KnowledgeBaseRequest.class);
        assertThat(fullWidthSpaceKbReq.visibilityScope()).isNull();
        assertThat(fullWidthSpaceKbReq.resolvedScope()).isEqualTo(VisibilityScope.PERSONAL);

        com.athena.mcp.model.McpModels.McpServerCreateRequest mcpReq =
                mapper.readValue(
                        "{\"name\":\"srv\",\"transport\":\"stdio\",\"command\":\"/bin/echo\",\"visibility_scope\":\"\u3000\"}",
                        com.athena.mcp.model.McpModels.McpServerCreateRequest.class);
        assertThat(mcpReq.visibilityScope()).isNull();
        assertThat(mcpReq.parsedVisibilityScope()).isEqualTo(VisibilityScope.COMPANY);

        KnowledgeBasePatchRequest patchReq =
                mapper.readValue(
                        """
                        {"visibility_scope":""}
                        """,
                        KnowledgeBasePatchRequest.class);
        assertThat(patchReq.isVisibilityScopeSet()).isTrue();
        assertThat(patchReq.getVisibilityScope()).isNull();
        assertThatThrownBy(() -> service.updateBase("u1", "kb_1", patchReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_scope_invalid");
    }
}
