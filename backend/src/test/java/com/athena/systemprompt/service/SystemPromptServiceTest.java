package com.athena.systemprompt.service;




import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptRestoreRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptSaveRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionListResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SystemPromptServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SystemPromptVersionMapper versionMapper;
    private SystemPromptSettingMapper settingMapper;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private SystemPromptService service;
    private AuthContext adminActor;

    @org.junit.jupiter.api.BeforeAll
    static void initMyBatisLambdaCache() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                SystemPromptSettingEntity.class);
    }

    @BeforeEach
    void setUp() {
        versionMapper = mock(SystemPromptVersionMapper.class);
        settingMapper = mock(SystemPromptSettingMapper.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);
        service = new SystemPromptService(
                versionMapper, settingMapper, authSessionMapper, userMapper, Clock.fixed(NOW, ZoneOffset.UTC));
        adminActor = new AuthContext(
                new AuthUser("u_admin", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
    }

    private void stubAdmin() {
        AuthSessionEntity ses = new AuthSessionEntity();
        ses.setId("ses_1");
        when(authSessionMapper.selectOne(any())).thenReturn(ses);
        UserEntity user = new UserEntity();
        user.setId("u_admin");
        user.setRole(UserRole.SUPER_ADMIN);
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(user);
    }

    private static SystemPromptVersionEntity ver(String id, String kind, String content) {
        SystemPromptVersionEntity v = new SystemPromptVersionEntity();
        v.setId(id);
        v.setKind(SystemPromptKind.fromValue(kind));
        v.setContent(content);
        v.setCreatedBy("u_admin");
        v.setCreatedAt(NOW);
        return v;
    }

    @Test
    void requireSuperAdmin_rejectsNonAdminOrInvalidSession() {
        AuthContext member = new AuthContext(
                new AuthUser("u1", "m@b.com", "M", UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL, null, null, NOW, NOW), "s1");
        assertThatThrownBy(() -> service.getCurrent(member, "main"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        when(authSessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.getCurrent(adminActor, "main"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");
    }

    @Test
    void getCurrentListAndGetVersion_coverSuccessAndErrors() {
        stubAdmin();
        assertThatThrownBy(() -> service.getCurrent(adminActor, "bad_kind"))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_invalid");

        when(settingMapper.selectById(SystemPromptKind.MAIN)).thenReturn(null);
        assertThatThrownBy(() -> service.getCurrent(adminActor, "main"))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_unavailable");

        SystemPromptSettingEntity setting = new SystemPromptSettingEntity();
        setting.setKind(SystemPromptKind.MAIN);
        setting.setCurrentVersionId("sysp_1");
        when(settingMapper.selectById(SystemPromptKind.MAIN)).thenReturn(setting);
        when(versionMapper.selectByIdAndKind("sysp_1", SystemPromptKind.MAIN)).thenReturn(ver("sysp_1", "main", "You are Athena."));
        assertThat(service.getCurrent(adminActor, "main").content()).isEqualTo("You are Athena.");

        // listVersions
        assertThatThrownBy(() -> service.listVersions(adminActor, "main", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_page_invalid");

        Page<SystemPromptVersionEntity> page = new Page<>(1, 10);
        page.setRecords(List.of(ver("sysp_1", "main", "You are Athena.")));
        page.setTotal(1L);
        when(versionMapper.selectPage(any(), any())).thenReturn(page);
        SystemPromptVersionListResponse list = service.listVersions(adminActor, "main", 1, 10);
        assertThat(list.total()).isEqualTo(1L);

        // getVersion
        assertThatThrownBy(() -> service.getVersion(adminActor, "main", ""))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_version_invalid");
        when(versionMapper.selectByIdAndKind("sysp_missing", SystemPromptKind.MAIN)).thenReturn(null);
        assertThatThrownBy(() -> service.getVersion(adminActor, "main", "sysp_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_not_found");
        assertThat(service.getVersion(adminActor, "main", "sysp_1").id()).isEqualTo("sysp_1");
    }

    @Test
    void saveAndRestore_enforceCasNoOpAndSwitchPointer() {
        stubAdmin();
        assertThatThrownBy(() -> service.save(adminActor, "main", new SystemPromptSaveRequest("   ", "sysp_1")))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_invalid");

        SystemPromptSettingEntity setting = new SystemPromptSettingEntity();
        setting.setKind(SystemPromptKind.MAIN);
        setting.setCurrentVersionId("sysp_1");
        when(settingMapper.selectByKindForUpdate(SystemPromptKind.MAIN)).thenReturn(setting);
        when(versionMapper.selectByIdAndKind("sysp_1", SystemPromptKind.MAIN)).thenReturn(ver("sysp_1", "main", "Old prompt"));

        // CAS mismatch
        assertThatThrownBy(() -> service.save(adminActor, "main", new SystemPromptSaveRequest("New", "sysp_stale")))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_version_conflict")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Same content -> no-op
        SystemPromptVersionResponse noOp = service.save(adminActor, "main", new SystemPromptSaveRequest("Old prompt", "sysp_1"));
        assertThat(noOp.id()).isEqualTo("sysp_1");
        verify(versionMapper, never()).insert(any(SystemPromptVersionEntity.class));

        // New content -> inserts and switches
        SystemPromptVersionResponse saved = service.save(adminActor, "main", new SystemPromptSaveRequest("New prompt", "sysp_1"));
        assertThat(saved.content()).isEqualTo("New prompt");
        verify(versionMapper).insert(any(SystemPromptVersionEntity.class));
        verify(settingMapper).update(any(), any());

        // Restore: CAS conflict + not found + success
        assertThatThrownBy(() -> service.restore(adminActor, "main", new SystemPromptRestoreRequest("sysp_0", "sysp_stale")))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_version_conflict");

        when(versionMapper.selectByIdAndKind("sysp_0", SystemPromptKind.MAIN)).thenReturn(null);
        assertThatThrownBy(() -> service.restore(adminActor, "main", new SystemPromptRestoreRequest("sysp_0", "sysp_1")))
                .isInstanceOf(DomainException.class)
                .hasMessage("system_prompt_not_found");

        when(versionMapper.selectByIdAndKind("sysp_0", SystemPromptKind.MAIN)).thenReturn(ver("sysp_0", "main", "Restored content"));
        SystemPromptVersionResponse restored = service.restore(adminActor, "main", new SystemPromptRestoreRequest("sysp_0", "sysp_1"));
        assertThat(restored.content()).isEqualTo("Restored content");
        assertThat(restored.restoredFromVersionId()).isEqualTo("sysp_0");
    }
}
