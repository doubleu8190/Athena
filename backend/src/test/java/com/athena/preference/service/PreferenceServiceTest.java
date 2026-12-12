package com.athena.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.PreferenceModels.PreferenceContext;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.preference.enums.UserMemorySource;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class PreferenceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private UserWorkProfileMapper profileMapper;
    private UserMemoryMapper memoryMapper;
    private UserMapper userMapper;
    private PreferenceService service;

    @BeforeEach
    void setUp() {
        profileMapper = mock(UserWorkProfileMapper.class);
        memoryMapper = mock(UserMemoryMapper.class);
        userMapper = mock(UserMapper.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        MemoryService memoryService =
                new MemoryService(
                        memoryMapper,
                        profileMapper,
                        userMapper,
                        mock(ProjectMapper.class),
                        mock(MemoryIndexService.class),
                        clock);
        service = new PreferenceService(profileMapper, memoryMapper, userMapper, clock, memoryService);
    }

    private static UserMemoryEntity mem(String id, String userId, String content, String source) {
        UserMemoryEntity m = new UserMemoryEntity();
        m.setId(id);
        m.setUserId(userId);
        m.setContent(content);
        m.setSource(UserMemorySource.fromValue(source));
        m.setCreatedAt(NOW);
        m.setUpdatedAt(NOW);
        return m;
    }

    @Test
    void getAndUpdatePreferences_insertsUpdatesAndValidates() {
        when(profileMapper.selectById("u1")).thenReturn(null);
        UserWorkProfileResponse def = service.getPreferences("u1");
        assertThat(def.customInstructions()).isEmpty();
        assertThat(def.memoryEnabled()).isTrue();
        assertThat(def.updatedAt()).isNull();

        assertThatThrownBy(() -> service.updatePreferences("u1", "hi", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("memory_enabled_invalid");

        when(userMapper.selectByIdForUpdate("u1")).thenReturn(null);
        assertThatThrownBy(() -> service.updatePreferences("u1", "hi", true))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_not_found");

        when(userMapper.selectByIdForUpdate("u1")).thenReturn(new UserEntity());
        UserWorkProfileResponse inserted = service.updatePreferences("u1", "Prefer concise Chinese.", true);
        assertThat(inserted.customInstructions()).isEqualTo("Prefer concise Chinese.");
        verify(profileMapper).insert(any(UserWorkProfileEntity.class));

        UserWorkProfileEntity existing = new UserWorkProfileEntity();
        existing.setUserId("u1");
        existing.setCustomInstructions("Old");
        existing.setMemoryEnabled(true);
        existing.setUpdatedAt(NOW);
        when(profileMapper.selectById("u1")).thenReturn(existing);
        assertThat(service.getPreferences("u1").customInstructions()).isEqualTo("Old");

        UserWorkProfileResponse updated = service.updatePreferences("u1", "New", false);
        assertThat(updated.memoryEnabled()).isFalse();
        verify(profileMapper).updateById(existing);
    }

    @Test
    void memoryCrud_enforcesQuotaMemoryDisabledAndNotFound() {
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(null);
        assertThatThrownBy(() -> service.createMemory("u1", "Remember X", UserMemorySource.MANUAL))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_not_found");

        when(userMapper.selectByIdForUpdate("u1")).thenReturn(new UserEntity());
        UserWorkProfileEntity disabledProfile = new UserWorkProfileEntity();
        disabledProfile.setMemoryEnabled(false);
        when(profileMapper.selectById("u1")).thenReturn(disabledProfile);
        assertThatThrownBy(() -> service.createMemory("u1", "Remember X", UserMemorySource.CHAT_EXPLICIT))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_disabled");

        // Quota exceeded
        when(memoryMapper.selectCount(any())).thenReturn((long) PreferenceModels.MAX_USER_MEMORIES_PER_USER);
        assertThatThrownBy(() -> service.createMemory("u1", "Remember X", UserMemorySource.MANUAL))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_limit_reached")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Create success
        when(memoryMapper.selectCount(any())).thenReturn(1L);
        UserMemoryResponse created = service.createMemory("u1", "Uses Java 21", null);
        assertThat(created.source()).isEqualTo(UserMemorySource.MANUAL);
        verify(memoryMapper).insert(any(UserMemoryEntity.class));

        // List
        when(memoryMapper.selectList(any())).thenReturn(List.of(mem("umem_1", "u1", "Uses Java 21", "manual")));
        UserMemoryListResponse list = service.listMemories("u1");
        assertThat(list.items()).hasSize(1);

        // Update & Delete not found + success
        when(memoryMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.updateMemory("u1", "umem_x", "new"))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_not_found");
        assertThatThrownBy(() -> service.deleteMemory("u1", "umem_x"))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_memory_not_found");

        UserMemoryEntity existing = mem("umem_1", "u1", "Old", "manual");
        when(memoryMapper.selectOne(any())).thenReturn(existing);
        UserMemoryResponse updated = service.updateMemory("u1", "umem_1", "Updated");
        assertThat(updated.content()).isEqualTo("Updated");
        verify(memoryMapper).updateById(existing);

        service.deleteMemory("u1", "umem_1");
        verify(memoryMapper).deleteById("umem_1");
    }

    @Test
    void buildPreferencePromptContext_respectsBudgetAndDisabledFlag() {
        UserWorkProfileEntity disabled = new UserWorkProfileEntity();
        disabled.setCustomInstructions("");
        disabled.setMemoryEnabled(false);
        when(profileMapper.selectById("u1")).thenReturn(disabled);
        PreferenceContext disabledCtx = service.getPreferenceContext("u1");
        assertThat(disabledCtx.memoryEnabled()).isFalse();
        assertThat(service.buildPreferencePromptContext("u1")).isNull();

        UserWorkProfileEntity enabled = new UserWorkProfileEntity();
        enabled.setCustomInstructions("Be brief.");
        enabled.setMemoryEnabled(true);
        when(profileMapper.selectById("u1")).thenReturn(enabled);
        when(memoryMapper.selectList(any())).thenReturn(List.of(
                mem("m1", "u1", "中文偏好测试", "manual"),
                mem("m2", "u1", "   ", "manual"),
                mem("m3", "u1", "长".repeat(600), "chat_explicit")));

        String prompt = service.buildPreferencePromptContext("u1");
        assertThat(prompt).contains("Be brief.").contains("中文偏好测试").doesNotContain("长".repeat(600));
        assertThat(PreferenceService.estimateTokens(null)).isZero();
        assertThat(PreferenceService.estimateTokens("中文abc")).isGreaterThan(0);
    }
}
