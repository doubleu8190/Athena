package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class MemoryServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

    private UserMemoryMapper memoryMapper;
    private UserWorkProfileMapper profileMapper;
    private UserMapper userMapper;
    private ProjectMapper projectMapper;
    private MemoryIndexService indexService;
    private MemoryService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(UserMemoryMapper.class);
        profileMapper = mock(UserWorkProfileMapper.class);
        userMapper = mock(UserMapper.class);
        projectMapper = mock(ProjectMapper.class);
        indexService = mock(MemoryIndexService.class);
        service =
                new MemoryService(
                        memoryMapper,
                        profileMapper,
                        userMapper,
                        projectMapper,
                        indexService,
                        Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static UserMemoryEntity entity(
            String id, String userId, String scope, String projectId, String category, boolean pinned, String content) {
        UserMemoryEntity e = new UserMemoryEntity();
        e.setId(id);
        e.setUserId(userId);
        e.setScope(MemoryScope.fromValue(scope));
        e.setProjectId(projectId);
        e.setCategory(MemoryCategory.fromValue(category));
        e.setPinned(pinned);
        e.setContent(content);
        e.setSource(UserMemorySource.MANUAL);
        e.setCreatedAt(NOW);
        e.setUpdatedAt(NOW);
        return e;
    }

    @Test
    void saveMemory_deduplicatesWithinScopeAndEnforcesProjectOwnership() {
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(new UserEntity());

        // 项目不存在或不属于用户时拒绝
        when(projectMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(
                        () ->
                                service.saveMemory(
                                        "u1",
                                        "项目口径",
                                        "project",
                                        "proj_other",
                                        "decision",
                                        false,
                                        UserMemorySource.MANUAL,
                                        null))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 个人作用域精确去重返回 UNCHANGED
        UserMemoryEntity existing =
                entity("umem_1", "u1", "personal", null, "preference", true, "默认用中文回复");
        when(memoryMapper.selectOne(any())).thenReturn(existing);
        SaveMemoryOutcome dup =
                service.saveMemory(
                        "u1",
                        "  默认用中文回复  ",
                        "personal",
                        null,
                        "preference",
                        true,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1");
        assertThat(dup.status()).isEqualTo(SaveMemoryStatus.UNCHANGED);
        assertThat(dup.memory().id()).isEqualTo("umem_1");
        verify(memoryMapper, never()).insert(any(UserMemoryEntity.class));

        // 正常创建项目记忆并异步索引
        ProjectEntity proj = new ProjectEntity();
        proj.setId("proj_1");
        proj.setOwnerId("u1");
        proj.setName("Q4 财报");
        when(projectMapper.selectOne(any())).thenReturn(proj);
        when(memoryMapper.selectOne(any())).thenReturn(null);
        when(memoryMapper.selectCount(any())).thenReturn(0L);

        SaveMemoryOutcome created =
                service.saveMemory(
                        "u1",
                        "金额统一用万元",
                        "project",
                        "proj_1",
                        "decision",
                        true,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1");
        assertThat(created.status()).isEqualTo(SaveMemoryStatus.CREATED);
        assertThat(created.memory().scope()).isEqualTo(MemoryScope.PROJECT);
        assertThat(created.memory().projectId()).isEqualTo("proj_1");
        assertThat(created.memory().projectName()).isEqualTo("Q4 财报");
        verify(memoryMapper).insert(any(UserMemoryEntity.class));
        verify(indexService).indexMemoryAsync(any(UserMemoryEntity.class));
    }

    @Test
    void saveMemory_enforcesPinnedQuota() {
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(new UserEntity());
        when(memoryMapper.selectOne(any())).thenReturn(null);
        when(memoryMapper.selectCount(any()))
                .thenReturn(5L) // total count
                .thenReturn((long) MemoryModels.MAX_PINNED_PER_SCOPE); // pinned count

        assertThatThrownBy(
                        () ->
                                service.saveMemory(
                                        "u1",
                                        "常驻偏好",
                                        "personal",
                                        null,
                                        "preference",
                                        true,
                                        UserMemorySource.MANUAL,
                                        null))
                .isInstanceOf(DomainException.class)
                .hasMessage("memory_pinned_limit_reached")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void searchMemories_usesQdrantOrderAndFallsBackToPostgresOnDegraded() {
        when(indexService.isAvailable()).thenReturn(true);
        when(indexService.searchCandidates(
                        eq("u1"), eq("proj_1"), eq("all"), eq(null), eq(null), eq("财报"), anyInt(), anyLong()))
                .thenReturn(new SearchCandidatesResult(List.of("m2", "m1"), false));

        UserMemoryEntity m1 = entity("m1", "u1", "personal", null, "fact", false, "财报格式");
        UserMemoryEntity m2 = entity("m2", "u1", "project", "proj_1", "decision", false, "Q4 财报口径");
        when(memoryMapper.selectList(any())).thenReturn(List.of(m1, m2));

        SearchMemoriesOutcome hit =
                service.searchMemories("u1", "proj_1", "财报", "all", null, null, 8, 4000, false);
        assertThat(hit.degraded()).isFalse();
        assertThat(hit.items()).extracting(UserMemoryResponse::id).containsExactly("m2", "m1");

        // 降级路径：Qdrant 不可用时回退 Postgres LIKE 查询
        when(indexService.searchCandidates(
                        eq("u1"), eq("proj_1"), eq("all"), eq(null), eq(null), eq("财报"), anyInt(), anyLong()))
                .thenReturn(new SearchCandidatesResult(List.of(), true));
        when(memoryMapper.selectList(any())).thenReturn(List.of(m2));

        SearchMemoriesOutcome degraded =
                service.searchMemories("u1", "proj_1", "财报", "all", null, null, 8, 4000, false);
        assertThat(degraded.degraded()).isTrue();
        assertThat(degraded.fallbackReason()).isEqualTo("qdrant_or_embedding_degraded");
        assertThat(degraded.items()).hasSize(1);

        // Qdrant 健康但返回空结果（如 V8 存量迁移记忆尚未入索引）时，由 Postgres 补齐并触发自愈索引
        when(indexService.searchCandidates(
                        eq("u1"), eq("proj_1"), eq("all"), eq(null), eq(null), eq("未索引"), anyInt(), anyLong()))
                .thenReturn(new SearchCandidatesResult(List.of(), false));
        UserMemoryEntity legacy = entity("m_legacy", "u1", "personal", null, "preference", true, "未索引旧记忆");
        when(memoryMapper.selectList(any())).thenReturn(List.of(legacy));

        SearchMemoriesOutcome healed =
                service.searchMemories("u1", "proj_1", "未索引", "all", null, null, 8, 4000, false);
        assertThat(healed.degraded()).isFalse();
        assertThat(healed.items()).extracting(UserMemoryResponse::id).containsExactly("m_legacy");
        verify(indexService).indexMemoryAsync(legacy);
    }

    @Test
    void listMemories_handlesPersonalMemoriesWithoutNpeWhenNoProjects() {
        UserMemoryEntity personal = entity("umem_p1", "u1", "personal", null, "preference", true, "个人偏好");
        when(memoryMapper.selectPage(any(), any())).thenReturn(null);
        when(memoryMapper.selectList(any())).thenReturn(List.of(personal));
        when(memoryMapper.selectCount(any())).thenReturn(1L);

        UserMemoryListResponse list =
                service.listMemories("u1", null, null, null, null, null, 1, 20);
        assertThat(list.items()).hasSize(1);
        assertThat(list.items().get(0).projectName()).isNull();
    }

    @Test
    void contextUpdateAndDelete_enforcesCurrentProjectBoundary() {
        UserMemoryEntity projectMem =
                entity("umem_proj", "u1", "project", "proj_1", "fact", false, "项目1事实");
        when(memoryMapper.selectOne(any())).thenReturn(projectMem);

        // 无项目会话或跨项目会话禁止修改/删除 proj_1 的记忆
        assertThatThrownBy(
                        () ->
                                service.updateMemoryInContext(
                                        "u1", null, "umem_proj", "篡改", null, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_not_found");
        assertThatThrownBy(
                        () ->
                                service.updateMemoryInContext(
                                        "u1", "proj_2", "umem_proj", "篡改", null, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_not_found");
        assertThatThrownBy(() -> service.deleteMemoryInContext("u1", "proj_2", "umem_proj"))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_not_found");

        // 同项目会话允许更新与删除
        UserMemoryResponse ok =
                service.updateMemoryInContext("u1", "proj_1", "umem_proj", "新事实", null, null);
        assertThat(ok.content()).isEqualTo("新事实");
        service.deleteMemoryInContext("u1", "proj_1", "umem_proj");
        verify(memoryMapper).deleteById("umem_proj");
    }

    @Test
    void updateMemory_preservesUpdatedAtWhenOnlyPinnedOrCategoryChanges() {
        Instant older = Instant.parse("2026-12-01T08:00:00Z");
        UserMemoryEntity mem = entity("umem_pin_test", "u1", "personal", null, "fact", false, "预算上限 30 万");
        mem.setUpdatedAt(older);
        when(memoryMapper.selectOne(any())).thenReturn(mem);

        // 仅置顶或改分类不刷新 updated_at
        UserMemoryResponse pinnedOnly =
                service.updateMemory("u1", "umem_pin_test", null, "decision", true);
        assertThat(pinnedOnly.pinned()).isTrue();
        assertThat(pinnedOnly.category()).isEqualTo(MemoryCategory.DECISION);
        assertThat(pinnedOnly.updatedAt()).isEqualTo(older);

        // 仅当正文实际变化时才刷新 updated_at
        UserMemoryResponse contentChanged =
                service.updateMemory("u1", "umem_pin_test", "预算上限 50 万", null, null);
        assertThat(contentChanged.content()).isEqualTo("预算上限 50 万");
        assertThat(contentChanged.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void buildMemoryPromptContext_rendersPinnedAndRecalledWithIdsAndRespectsDisabled() {
        UserWorkProfileEntity disabled = new UserWorkProfileEntity();
        disabled.setMemoryEnabled(false);
        when(profileMapper.selectById("u1")).thenReturn(disabled);
        assertThat(service.buildMemoryPromptContext("u1", "proj_1", "hello")).isNull();

        UserWorkProfileEntity enabled = new UserWorkProfileEntity();
        enabled.setMemoryEnabled(true);
        when(profileMapper.selectById("u1")).thenReturn(enabled);

        UserMemoryEntity pinned = entity("umem_pin", "u1", "personal", null, "preference", true, "先给结论");
        UserMemoryEntity recalled = entity("umem_rec", "u1", "project", "proj_1", "fact", false, "预算上限 50 万");

        when(indexService.isAvailable()).thenReturn(true);
        when(indexService.searchCandidates(
                        eq("u1"), eq("proj_1"), eq("all"), eq(null), eq(false), eq("预算多少"), anyInt(), anyLong()))
                .thenReturn(new SearchCandidatesResult(List.of("umem_rec"), false));
        when(memoryMapper.selectList(any()))
                .thenReturn(List.of(pinned)) // loadScopedRows
                .thenReturn(List.of(recalled)); // hydrateOrderedCandidates

        String ctx = service.buildMemoryPromptContext("u1", "proj_1", "预算多少");
        assertThat(ctx)
                .contains("<user_pinned_memories>")
                .contains("[umem_pin | 2026-12-09 18:00:00]")
                .contains("先给结论")
                .contains("<user_recalled_memories>")
                .contains("[umem_rec | 2026-12-09 18:00:00]")
                .contains("预算上限 50 万");
    }

    @Test
    void deleteProjectMemories_cleansPostgresAndQdrant() {
        service.deleteProjectMemories("u1", "proj_1");
        verify(memoryMapper).delete(any());
        verify(indexService).deleteProjectMemoriesAsync("u1", "proj_1");
    }
}
