package com.athena.auth.service;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 实时会话与超级管理员角色数据库复核组件：防止降权或会话吊销后的残留访问。
 */
@Component
public class SuperAdminSessionVerifier {

    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final Clock clock;

    public SuperAdminSessionVerifier(
            AuthSessionMapper authSessionMapper, UserMapper userMapper, Clock clock) {
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.clock = clock;
    }

    /**
     * 校验当前会话有效且对应用户处于活跃状态（不限制超级管理员角色）。
     */
    public void requireActiveUser(AuthContext actor, String sessionInvalidCode) {
        verifySessionAndRole(
                actor,
                false,
                false,
                HttpStatus.UNAUTHORIZED,
                sessionInvalidCode,
                HttpStatus.UNAUTHORIZED,
                sessionInvalidCode,
                true);
    }

    /**
     * 实时复核超级管理员会话与角色，全部校验失败统一返回 403 与指定错误码。
     */
    public void requireSuperAdmin(AuthContext actor, String forbiddenCode) {
        verifySessionAndRole(
                actor,
                true,
                true,
                HttpStatus.FORBIDDEN,
                forbiddenCode,
                HttpStatus.FORBIDDEN,
                forbiddenCode,
                false);
    }

    /**
     * 实时复核超级管理员会话与角色，允许区分会话失效（401）与无权限/权限变更（403）错误码。
     */
    public void requireSuperAdmin(
            AuthContext actor,
            boolean checkActorRoleFirst,
            String sessionInvalidCode,
            String forbiddenCode,
            boolean inactiveUserAsSessionInvalid) {
        verifySessionAndRole(
                actor,
                checkActorRoleFirst,
                true,
                HttpStatus.UNAUTHORIZED,
                sessionInvalidCode,
                HttpStatus.FORBIDDEN,
                forbiddenCode,
                inactiveUserAsSessionInvalid);
    }

    @SuppressWarnings("null")
    private void verifySessionAndRole(
            AuthContext actor,
            boolean checkActorRoleFirst,
            boolean requireSuperAdmin,
            HttpStatus sessionInvalidStatus,
            String sessionInvalidCode,
            HttpStatus forbiddenStatus,
            String forbiddenCode,
            boolean inactiveUserAsSessionInvalid) {
        if (checkActorRoleFirst
                && (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN)) {
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(sessionInvalidStatus, sessionInvalidCode);
        }
        Instant now = clock.instant();
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, actor.sessionId())
                        .eq(AuthSessionEntity::getUserId, actor.user().id())
                        .isNull(AuthSessionEntity::getRevokedAt)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            throw new DomainException(sessionInvalidStatus, sessionInvalidCode);
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, actor.user().id())
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                        .isNull(UserEntity::getDeletedAt));
        if (user == null) {
            if (inactiveUserAsSessionInvalid) {
                throw new DomainException(sessionInvalidStatus, sessionInvalidCode);
            }
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
        if (requireSuperAdmin && user.getRole() != UserRole.SUPER_ADMIN) {
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
    }
}
