package com.athena.systemprompt.service;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.Ids;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.UserRole;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptRestoreRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptSaveRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionListResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionSummary;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.model.SystemPromptModels;

/**
 * 管理员系统提示词版本管理应用服务（对齐 Athena_v2 app/system_prompt/service.py）。
 */
@Service
public class SystemPromptService {

    public static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> VALID_KINDS = Set.of("main", "compression");

    private final SystemPromptVersionMapper versionMapper;
    private final SystemPromptSettingMapper settingMapper;
    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final Clock clock;

    @Autowired
    public SystemPromptService(
            SystemPromptVersionMapper versionMapper,
            SystemPromptSettingMapper settingMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper) {
        this(
                versionMapper,
                settingMapper,
                authSessionMapper,
                userMapper,
                Clock.systemUTC());
    }

    SystemPromptService(
            SystemPromptVersionMapper versionMapper,
            SystemPromptSettingMapper settingMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            Clock clock) {
        this.versionMapper = versionMapper;
        this.settingMapper = settingMapper;
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.clock = clock;
    }

    /**
     * 读取指定类别当前生效正文。
     */
    public SystemPromptVersionResponse getCurrent(AuthContext actor, String kind) {
        requireSuperAdmin(actor);
        String validKind = normalizeKind(kind);
        SystemPromptSettingEntity setting = settingMapper.selectById(validKind);
        if (setting == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        SystemPromptVersionEntity version =
                versionMapper.selectByIdAndKind(setting.getCurrentVersionId(), validKind);
        if (version == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        return SystemPromptVersionResponse.fromEntity(version);
    }

    /**
     * 分页读取指定类别历史版本元数据（不返回正文）。
     */
    public SystemPromptVersionListResponse listVersions(
            AuthContext actor, String kind, int page, int pageSize) {
        requireSuperAdmin(actor);
        String validKind = normalizeKind(kind);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "system_prompt_page_invalid");
        }
        Page<SystemPromptVersionEntity> result = versionMapper.selectPage(
                new Page<>(page, pageSize),
                new LambdaQueryWrapper<SystemPromptVersionEntity>()
                        .eq(SystemPromptVersionEntity::getKind, validKind)
                        .orderByDesc(SystemPromptVersionEntity::getCreatedAt)
                        .orderByDesc(SystemPromptVersionEntity::getId));
        List<SystemPromptVersionSummary> items = result.getRecords().stream()
                .map(SystemPromptVersionSummary::fromEntity)
                .toList();
        return new SystemPromptVersionListResponse(items, page, pageSize, result.getTotal());
    }

    /**
     * 读取同类别历史版本完整正文。
     */
    public SystemPromptVersionResponse getVersion(
            AuthContext actor, String kind, String versionId) {
        requireSuperAdmin(actor);
        String validKind = normalizeKind(kind);
        validateVersionId(versionId);
        SystemPromptVersionEntity version = versionMapper.selectByIdAndKind(versionId, validKind);
        if (version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "system_prompt_not_found");
        }
        return SystemPromptVersionResponse.fromEntity(version);
    }

    /**
     * 事务内复核 super_admin 会话与 CAS 基线，创建新版本并原子切换当前指针。
     */
    @Transactional(rollbackFor = Exception.class)
    public SystemPromptVersionResponse save(
            AuthContext actor, String kind, SystemPromptSaveRequest request) {
        requireSuperAdmin(actor);
        String validKind = normalizeKind(kind);
        validateContent(request.content());
        validateVersionId(request.expectedCurrentVersionId());

        SystemPromptSettingEntity setting = settingMapper.selectByKindForUpdate(validKind);
        if (setting == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        SystemPromptVersionEntity current =
                versionMapper.selectByIdAndKind(setting.getCurrentVersionId(), validKind);
        if (current == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        if (!setting.getCurrentVersionId().equals(request.expectedCurrentVersionId())) {
            throw new DomainException(HttpStatus.CONFLICT, "system_prompt_version_conflict");
        }
        if (current.getContent().equals(request.content())) {
            return SystemPromptVersionResponse.fromEntity(current);
        }

        return insertAndSwitch(
                setting, validKind, request.content(), actor.user().id(), null);
    }

    /**
     * 事务内复核 super_admin 会话与 CAS 基线，从同类历史正文生成新版本并切换指针。
     */
    @Transactional(rollbackFor = Exception.class)
    public SystemPromptVersionResponse restore(
            AuthContext actor, String kind, SystemPromptRestoreRequest request) {
        requireSuperAdmin(actor);
        String validKind = normalizeKind(kind);
        validateVersionId(request.sourceVersionId());
        validateVersionId(request.expectedCurrentVersionId());

        SystemPromptSettingEntity setting = settingMapper.selectByKindForUpdate(validKind);
        if (setting == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        SystemPromptVersionEntity current =
                versionMapper.selectByIdAndKind(setting.getCurrentVersionId(), validKind);
        if (current == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        if (!setting.getCurrentVersionId().equals(request.expectedCurrentVersionId())) {
            throw new DomainException(HttpStatus.CONFLICT, "system_prompt_version_conflict");
        }

        SystemPromptVersionEntity source =
                versionMapper.selectByIdAndKind(request.sourceVersionId(), validKind);
        if (source == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "system_prompt_not_found");
        }

        return insertAndSwitch(
                setting,
                validKind,
                source.getContent(),
                actor.user().id(),
                source.getId());
    }

    private SystemPromptVersionResponse insertAndSwitch(
            SystemPromptSettingEntity setting,
            String kind,
            String content,
            String createdBy,
            String restoredFromVersionId) {
        Instant now = clock.instant();
        SystemPromptVersionEntity entity = new SystemPromptVersionEntity();
        entity.setId(Ids.newId("sysp"));
        entity.setKind(kind);
        entity.setContent(content);
        entity.setCreatedBy(createdBy);
        entity.setCreatedAt(now);
        entity.setRestoredFromVersionId(restoredFromVersionId);
        // 复合外键要求版本行先落库，再切换当前指针
        versionMapper.insert(entity);

        settingMapper.update(
                null,
                new LambdaUpdateWrapper<SystemPromptSettingEntity>()
                        .eq(SystemPromptSettingEntity::getKind, kind)
                        .set(SystemPromptSettingEntity::getCurrentVersionId, entity.getId()));
        return SystemPromptVersionResponse.fromEntity(entity);
    }

    /**
     * 实时复核当前登录会话与数据库中的 super_admin 角色，防止降权/注销后残留访问。
     */
    private void requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        Instant now = clock.instant();
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, actor.sessionId())
                        .eq(AuthSessionEntity::getUserId, actor.user().id())
                        .isNull(AuthSessionEntity::getRevokedTime)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, actor.user().id())
                        .eq(UserEntity::getStatus, "active")
                        .isNull(UserEntity::getDeletedTime));
        if (user == null || !UserRole.SUPER_ADMIN.value().equals(user.getRole())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    private static String normalizeKind(String kind) {
        if (kind == null || !VALID_KINDS.contains(kind)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "system_prompt_invalid");
        }
        return kind;
    }

    private static void validateContent(String content) {
        if (content == null
                || content.trim().isEmpty()
                || content.length() > SystemPromptModels.MAX_SYSTEM_PROMPT_CONTENT_CHARACTERS) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "system_prompt_invalid");
        }
    }

    private static void validateVersionId(String versionId) {
        if (versionId == null || versionId.isEmpty() || versionId.length() > 128) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "system_prompt_version_invalid");
        }
    }
}
