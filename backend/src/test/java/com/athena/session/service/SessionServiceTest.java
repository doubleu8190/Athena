package com.athena.session.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.model.SessionModels.SessionCreateRequest;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
import com.athena.session.model.SessionModels.SessionUpdateRequest;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SessionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SessionMapper sessionMapper;
    private ProjectMapper projectMapper;
    private SessionService service;

    @org.junit.jupiter.api.BeforeAll
    static void initMyBatisLambdaCache() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                SessionEntity.class);
    }

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        projectMapper = mock(ProjectMapper.class);
        service = new SessionService(sessionMapper, projectMapper, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static SessionEntity session(String id, String ownerId, String title, String projectId) {
        SessionEntity s = new SessionEntity();
        s.setId(id);
        s.setOwnerId(ownerId);
        s.setTitle(title);
        s.setProjectId(projectId);
        s.setLastMessageSequence(0L);
        s.setCreatedAt(NOW);
        s.setUpdatedAt(NOW);
        return s;
    }

    @Test
    void create_validatesOwnerTitleAndProject() {
        assertThatThrownBy(() -> service.create("  ", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("   ", null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_title_invalid");
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("bad\ntitle", null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_title_invalid");
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("ok", "   ")))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        when(projectMapper.selectActiveByIdAndOwnerForShare("p_missing", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("ok", "p_missing")))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        when(projectMapper.selectActiveByIdAndOwnerForShare("p1", "u1")).thenReturn(new ProjectEntity());
        SessionResponse resp = service.create("u1", new SessionCreateRequest("  My Chat  ", "p1"));
        assertThat(resp.title()).isEqualTo("My Chat");
        assertThat(resp.projectId()).isEqualTo("p1");
        verify(sessionMapper).insert(any(SessionEntity.class));
    }

    @Test
    void get_andList_handleFiltersAndValidation() {
        assertThatThrownBy(() -> service.get("u1", "  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        when(sessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.get("u1", "sess_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        SessionEntity s1 = session("sess_1", "u1", "Chat 1", "p1");
        when(sessionMapper.selectOne(any())).thenReturn(s1);
        assertThat(service.get("u1", "sess_1").title()).isEqualTo("Chat 1");

        // List validation
        assertThatThrownBy(() -> service.list("u1", 0, 10, null, false, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");
        assertThatThrownBy(() -> service.list("u1", 1, 10, "p1", true, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");
        assertThatThrownBy(() -> service.list("u1", 1, 10, "   ", false, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");
        assertThatThrownBy(() -> service.list("u1", 1, 10, null, false, "a".repeat(121)))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");

        Page<SessionEntity> page = new Page<>(1, 10);
        page.setRecords(List.of(s1));
        page.setTotal(1L);
        when(sessionMapper.selectPage(any(), any())).thenReturn(page);
        SessionListResponse list = service.list("u1", 1, 10, "p1", false, "100%_test\\q");
        assertThat(list.total()).isEqualTo(1L);
        assertThat(list.items()).hasSize(1);

        SessionListResponse unboundList = service.list("u1", 1, 10, null, true, "  ");
        assertThat(unboundList.items()).hasSize(1);
    }

    @Test
    void update_handlesNoOpTitleProjectChangeAndActiveRunConflict() {
        SessionUpdateRequest emptyReq = new SessionUpdateRequest();
        assertThatThrownBy(() -> service.update("u1", "sess_1", emptyReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_update_invalid");

        SessionUpdateRequest titleReq = new SessionUpdateRequest();
        titleReq.setTitle("Same");
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.update("u1", "sess_1", titleReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        // No-op when title unchanged
        SessionEntity s1 = session("sess_1", "u1", "Same", "p1");
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(s1);
        service.update("u1", "sess_1", titleReq);
        verify(sessionMapper, never()).update(any(), any());

        // Project change blocked by active run
        SessionUpdateRequest projReq = new SessionUpdateRequest();
        projReq.setProjectId("p2");
        when(sessionMapper.countActiveRuns("sess_1")).thenReturn(1L);
        assertThatThrownBy(() -> service.update("u1", "sess_1", projReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_has_active_run")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Project change with missing project
        when(sessionMapper.countActiveRuns("sess_1")).thenReturn(0L);
        when(projectMapper.selectActiveByIdAndOwnerForShare("p2", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.update("u1", "sess_1", projReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        // Successful title + project update
        projReq.setTitle("New Title");
        when(projectMapper.selectActiveByIdAndOwnerForShare("p2", "u1")).thenReturn(new ProjectEntity());
        SessionResponse updated = service.update("u1", "sess_1", projReq);
        assertThat(updated.title()).isEqualTo("New Title");
        assertThat(updated.projectId()).isEqualTo("p2");
        verify(sessionMapper).update(any(), any());
    }

    @Test
    void delete_handlesNotFoundIdempotentDeletedActiveRunAndSuccess() {
        when(sessionMapper.selectByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.delete("u1", "sess_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        SessionEntity alreadyDeleted = session("sess_1", "u1", "T", null);
        alreadyDeleted.setDeletedTime(NOW);
        when(sessionMapper.selectByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(alreadyDeleted);
        service.delete("u1", "sess_1");
        verify(sessionMapper, never()).update(any(), any());

        SessionEntity active = session("sess_1", "u1", "T", null);
        when(sessionMapper.selectByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(active);
        when(sessionMapper.countActiveRuns("sess_1")).thenReturn(2L);
        assertThatThrownBy(() -> service.delete("u1", "sess_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_has_active_run");

        when(sessionMapper.countActiveRuns("sess_1")).thenReturn(0L);
        service.delete("u1", "sess_1");
        verify(sessionMapper).update(any(), any());
    }
}
