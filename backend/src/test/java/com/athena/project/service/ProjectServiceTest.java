package com.athena.project.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.memory.service.MemoryService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ProjectServiceTest {

    private ProjectMapper projectMapper;
    private SessionMapper sessionMapper;
    private ProjectService projectService;
    private final Instant now = Instant.parse("2026-12-02T14:30:00Z");

    @BeforeEach
    void setup() {
        projectMapper = mock(ProjectMapper.class);
        sessionMapper = mock(SessionMapper.class);
        projectService =
                new ProjectService(
                        projectMapper,
                        sessionMapper,
                        Clock.fixed(now, ZoneOffset.UTC),
                        mock(MemoryService.class));
    }

    private ProjectEntity sampleProject() {
        ProjectEntity entity = new ProjectEntity();
        entity.setId("proj_1");
        entity.setOwnerId("usr_1");
        entity.setName("HRBP 运营中心");
        entity.setDescription("旧描述");
        entity.setInstructions("旧指令");
        entity.setDefaultSkillIds(List.of("skill_old"));
        entity.setCreatedAt(now.minusSeconds(3600));
        entity.setUpdatedAt(now.minusSeconds(3600));
        return entity;
    }

    @Test
    void updatesInstructionsAndDefaultSkillsViaExplicitMapper() {
        ProjectEntity existing = sampleProject();
        when(projectMapper.selectByIdAndOwnerForUpdate("proj_1", "usr_1")).thenReturn(existing);
        when(projectMapper.updateProjectFields(any(ProjectEntity.class))).thenReturn(1);

        ProjectUpdateRequest req = new ProjectUpdateRequest();
        req.setInstructions("  纯自然语言薪酬审查指令  ");
        req.setDefaultSkillIds(List.of("skill_pkg", "skill_pkg", "skill_extra"));

        ProjectResponse resp = projectService.update("usr_1", "proj_1", req);

        ArgumentCaptor<ProjectEntity> captor = ArgumentCaptor.forClass(ProjectEntity.class);
        verify(projectMapper).updateProjectFields(captor.capture());
        verify(projectMapper, never()).update(any(), any());

        ProjectEntity persisted = captor.getValue();
        assertEquals("纯自然语言薪酬审查指令", persisted.getInstructions());
        assertEquals(List.of("skill_pkg", "skill_extra"), persisted.getDefaultSkillIds());
        assertEquals(now, persisted.getUpdatedAt());
        assertEquals(List.of("skill_pkg", "skill_extra"), resp.defaultSkillIds());
        assertEquals("纯自然语言薪酬审查指令", resp.instructions());
    }

    @Test
    void partialUpdatePreservesExistingDefaultSkillsAndAllowsClearingDescription() {
        ProjectEntity existing = sampleProject();
        when(projectMapper.selectByIdAndOwnerForUpdate("proj_1", "usr_1")).thenReturn(existing);
        when(projectMapper.updateProjectFields(any(ProjectEntity.class))).thenReturn(1);

        ProjectUpdateRequest req = new ProjectUpdateRequest();
        req.setDescription(null);
        req.setInstructions("更新后的自然语言指令");

        ProjectResponse resp = projectService.update("usr_1", "proj_1", req);

        ArgumentCaptor<ProjectEntity> captor = ArgumentCaptor.forClass(ProjectEntity.class);
        verify(projectMapper).updateProjectFields(captor.capture());

        ProjectEntity persisted = captor.getValue();
        assertNull(persisted.getDescription());
        assertEquals("更新后的自然语言指令", persisted.getInstructions());
        assertEquals(List.of("skill_old"), persisted.getDefaultSkillIds());
        assertNull(resp.description());
        assertEquals(List.of("skill_old"), resp.defaultSkillIds());
    }
}
