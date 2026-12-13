package com.athena.eval.service;



import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.MemoryCategory;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.enums.UserMemorySource;
import com.athena.project.mapper.ProjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class EvalMemoryIsolationTest {

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");

    private UserMemoryMapper memoryMapper;
    private UserWorkProfileMapper profileMapper;
    private UserMapper userMapper;
    private ProjectMapper projectMapper;
    private MemoryIndexService indexService;
    private MemoryService memoryService;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(UserMemoryMapper.class);
        profileMapper = mock(UserWorkProfileMapper.class);
        userMapper = mock(UserMapper.class);
        projectMapper = mock(ProjectMapper.class);
        indexService = mock(MemoryIndexService.class);
        memoryService =
                new MemoryService(
                        memoryMapper,
                        profileMapper,
                        userMapper,
                        projectMapper,
                        indexService,
                        Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void evalSaveSetsEvalTrialIdAndSkipsQdrantIndexing() {
        UserEntity user = new UserEntity();
        user.setId("user_admin");
        when(userMapper.selectByIdForUpdate("user_admin")).thenReturn(user);
        when(memoryMapper.selectOne(any())).thenReturn(null);
        when(memoryMapper.selectCount(any())).thenReturn(0L);

        SaveMemoryOutcome outcome =
                memoryService.saveMemory(
                        "user_admin",
                        "评测临时偏好：回答控制在三句话以内",
                        "personal",
                        null,
                        "preference",
                        true,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_eval_1",
                        "etrial_123");

        assertThat(outcome.status()).isEqualTo(SaveMemoryStatus.CREATED);
        ArgumentCaptor<UserMemoryEntity> captor = ArgumentCaptor.forClass(UserMemoryEntity.class);
        verify(memoryMapper).insert(captor.capture());
        assertThat(captor.getValue().getEvalTrialId()).isEqualTo("etrial_123");
        verify(indexService, never()).indexMemoryAsync(any());
    }

    @Test
    void evalSearchSkipsQdrantAndUsesPostgresTrialScope() {
        when(indexService.isAvailable()).thenReturn(true);
        UserMemoryEntity row = new UserMemoryEntity();
        row.setId("umem_eval_1");
        row.setUserId("user_admin");
        row.setScope(MemoryScope.PERSONAL);
        row.setCategory(MemoryCategory.FACT);
        row.setPinned(false);
        row.setContent("评测隔离事实");
        row.setSource(UserMemorySource.MANUAL);
        row.setEvalTrialId("etrial_123");
        row.setCreatedAt(NOW);
        row.setUpdatedAt(NOW);
        when(memoryMapper.selectList(any())).thenReturn(List.of(row));

        SearchMemoriesOutcome outcome =
                memoryService.searchMemories(
                        "user_admin",
                        null,
                        "隔离",
                        "all",
                        null,
                        null,
                        5,
                        1500L,
                        true,
                        "etrial_123");

        assertThat(outcome.items()).hasSize(1);
        assertThat(outcome.items().get(0).id()).isEqualTo("umem_eval_1");
        verify(indexService, never())
                .searchCandidates(any(), any(), any(), any(), any(), any(), any(Integer.class), any(Long.class));
    }
}
