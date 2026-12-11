package com.athena.project.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.memory.service.MemoryService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.model.ProjectModels.ProjectCreateRequest;
import com.athena.project.model.ProjectModels.ProjectListResponse;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ProjectServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private ProjectMapper projectMapper;
    private SessionMapper sessionMapper;
    private ProjectService service;

    @BeforeAll
    static void initLambdaCache() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                ProjectEntity.class);
    }

    @BeforeEach
    void setUp() {
        projectMapper = mock(ProjectMapper.class);
        sessionMapper = mock(SessionMapper.class);
        service =
                new ProjectService(
                        projectMapper,
                        sessionMapper,
                        Clock.fixed(NOW, ZoneOffset.UTC),
                        mock(MemoryService.class));
    }

    private static ProjectEntity project(String id, String ownerId, String name) {
        ProjectEntity e = new ProjectEntity();
        e.setId(id);
        e.setOwnerId(ownerId);
        e.setName(name);
        e.setDefaultSkillIds(List.of("sk_1"));
        e.setCreatedAt(NOW);
        e.setUpdatedAt(NOW);
        return e;
    }

    @Test
    void create_validatesAllFieldsAndNormalizesInputs() {
        assertThatThrownBy(() -> service.create("  ", new ProjectCreateRequest("P", null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("   ", null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_name_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("bad\nname", null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_name_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", "bad\ndesc", null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_description_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", "a".repeat(501), null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_description_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", null, "bad\u0000inst", null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_instructions_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", null, "a".repeat(8001), null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_instructions_invalid");

        List<String> tooManySkills = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooManySkills.add("sk_" + i);
        }
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", null, null, tooManySkills)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_default_skill_ids_invalid");
        assertThatThrownBy(() -> service.create("u1", new ProjectCreateRequest("OK", null, null, List.of("  "))))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_default_skill_ids_invalid");

        ProjectResponse res = service.create(
                "u1",
                new ProjectCreateRequest("  My Project  ", "  Desc  ", "Line1\nLine2", List.of("sk_1", "sk_1", "sk_2")));
        assertThat(res.name()).isEqualTo("My Project");
        assertThat(res.description()).isEqualTo("Desc");
        assertThat(res.instructions()).isEqualTo("Line1\nLine2");
        assertThat(res.defaultSkillIds()).containsExactly("sk_1", "sk_2");
        verify(projectMapper).insert(any(ProjectEntity.class));
    }

    @Test
    void getListAndUpdate() {
        when(projectMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.get("u1", "p_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        ProjectEntity p1 = project("p1", "u1", "Alpha");
        when(projectMapper.selectOne(any())).thenReturn(p1);
        assertThat(service.get("u1", "p1").name()).isEqualTo("Alpha");

        assertThatThrownBy(() -> service.list("u1", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");

        Page<ProjectEntity> page = new Page<>(1, 10);
        page.setRecords(List.of(p1));
        page.setTotal(1L);
        when(projectMapper.selectPage(any(), any())).thenReturn(page);
        ProjectListResponse list = service.list("u1", 1, 10);
        assertThat(list.total()).isEqualTo(1L);

        // Update empty request
        ProjectUpdateRequest emptyReq = new ProjectUpdateRequest();
        assertThatThrownBy(() -> service.update("u1", "p1", emptyReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_update_invalid");

        ProjectUpdateRequest req = new ProjectUpdateRequest();
        req.setName("Beta");
        req.setDescription("  ");
        req.setInstructions("New inst");
        req.setDefaultSkillIds(List.of("sk_9"));

        when(projectMapper.selectByIdAndOwnerForUpdate("p1", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.update("u1", "p1", req))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        when(projectMapper.selectByIdAndOwnerForUpdate("p1", "u1")).thenReturn(p1);
        ProjectResponse updated = service.update("u1", "p1", req);
        assertThat(updated.name()).isEqualTo("Beta");
        assertThat(updated.description()).isNull();
        assertThat(updated.defaultSkillIds()).containsExactly("sk_9");
        verify(projectMapper).updateProjectFields(p1);
    }

    @Test
    void delete_handlesNotFoundAlreadyDeletedDetachConflictsAndSuccess() {
        when(projectMapper.selectByIdAndOwnerForUpdate("p_missing", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.delete("u1", "p_missing", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        ProjectEntity deleted = project("p_del", "u1", "Del");
        deleted.setDeletedAt(NOW);
        when(projectMapper.selectByIdAndOwnerForUpdate("p_del", "u1")).thenReturn(deleted);
        service.delete("u1", "p_del", false);
        verify(projectMapper, never()).deleteProjectKnowledgeBindings(any(), any());

        ProjectEntity active = project("p1", "u1", "Active");
        when(projectMapper.selectByIdAndOwnerForUpdate("p1", "u1")).thenReturn(active);

        // detachSessions=false with existing session -> 409 project_has_sessions
        when(sessionMapper.hasActiveSessionForProject("u1", "p1")).thenReturn(true);
        assertThatThrownBy(() -> service.delete("u1", "p1", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_has_sessions")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // detachSessions=true with active run -> 409 session_has_active_run
        when(sessionMapper.selectActiveSessionIdsByProjectForUpdate("u1", "p1")).thenReturn(List.of("s1"));
        when(sessionMapper.countActiveRunsBySessionIds(List.of("s1"))).thenReturn(1L);
        assertThatThrownBy(() -> service.delete("u1", "p1", true))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_has_active_run");

        // detachSessions=true with no active run -> detaches & soft-deletes
        when(sessionMapper.countActiveRunsBySessionIds(List.of("s1"))).thenReturn(0L);
        service.delete("u1", "p1", true);
        verify(sessionMapper).detachProjectSessions("u1", "p1");
        verify(projectMapper).deleteProjectKnowledgeBindings("p1", "u1");
        verify(projectMapper).update(any(), any());
    }
}
