package com.athena.auth.service;

import com.athena.auth.model.AuthModels.AuthProvidersResponse;
import com.athena.auth.model.AuthModels.IssuedAuthResult;
import com.athena.auth.model.AuthModels.MockUserListResponse;
import com.athena.auth.model.AuthModels.MockUserResponse;
import com.athena.auth.model.AuthModels.UserOrgMembership;
import com.athena.auth.model.AuthModels.UserResponse;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.model.OrgModels.FeishuUserIdentity;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.service.OrgService;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.model.Authenticator;
import com.athena.security.model.UserRole;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.model.AuthModels;

/**
 * 企业身份认证核心服务：本地应急登录、飞书原生 SSO、非生产 Mock 快捷登录与会话生命周期管理。
 */
@Service
@Primary
public class AuthService implements Authenticator {

    public static final int MIN_PASSWORD_LENGTH = 12;
    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int MAX_EMAIL_LENGTH = 320;
    public static final int MAX_DISPLAY_NAME_LENGTH = 80;
    public static final int MAX_TOKEN_LENGTH = 512;
    public static final int DEFAULT_SESSION_SECONDS = 7 * 24 * 60 * 60;
    public static final int REMEMBER_SESSION_SECONDS = 30 * 24 * 60 * 60;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(15);

    public record FeishuCallbackResult(IssuedAuthResult issued, String returnTo) {}

    public record BootstrapSuperAdminResult(AuthUser user, boolean created) {}

    private final UserMapper userMapper;
    private final AuthSessionMapper authSessionMapper;
    private final OrgService orgService;
    private final FeishuClient feishuClient;
    private final OAuthStateStore oauthStateStore;
    private final LoginRateLimiter rateLimiter;
    private final Argon2PasswordHasher passwordHasher;
    private final AthenaProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired
    public AuthService(
            UserMapper userMapper,
            AuthSessionMapper authSessionMapper,
            OrgService orgService,
            FeishuClient feishuClient,
            OAuthStateStore oauthStateStore,
            LoginRateLimiter rateLimiter,
            Argon2PasswordHasher passwordHasher,
            AthenaProperties properties,
            TransactionTemplate transactionTemplate) {
        this(
                userMapper,
                authSessionMapper,
                orgService,
                feishuClient,
                oauthStateStore,
                rateLimiter,
                passwordHasher,
                properties,
                transactionTemplate,
                Clock.systemUTC());
    }

    AuthService(
            UserMapper userMapper,
            AuthSessionMapper authSessionMapper,
            OrgService orgService,
            FeishuClient feishuClient,
            OAuthStateStore oauthStateStore,
            LoginRateLimiter rateLimiter,
            Argon2PasswordHasher passwordHasher,
            AthenaProperties properties,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.userMapper = userMapper;
        this.authSessionMapper = authSessionMapper;
        this.orgService = orgService;
        this.feishuClient = feishuClient;
        this.oauthStateStore = oauthStateStore;
        this.rateLimiter = rateLimiter;
        this.passwordHasher = passwordHasher;
        this.properties = properties;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    public boolean isFeishuEnabled() {
        return feishuClient.isEnabled();
    }

    public boolean isMockEnabled() {
        return !properties.isProduction() && properties.isAuthMockEnabled();
    }

    public AuthProvidersResponse getProviders() {
        return new AuthProvidersResponse(isFeishuEnabled(), true, isMockEnabled());
    }

    /**
     * 验证原始 Cookie Token 并返回登录上下文（含滑动续期）；无效或过期返回 null。
     */
    @Override
    public AuthContext authenticate(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LENGTH) {
            return null;
        }
        Instant now = clock.instant();
        String tokenHash = AuthModels.sha256Hex(token);
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getTokenHash, tokenHash)
                        .isNull(AuthSessionEntity::getRevokedTime)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            return null;
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, session.getUserId())
                        .eq(UserEntity::getStatus, "active")
                        .isNull(UserEntity::getDeletedTime));
        if (user == null) {
            return null;
        }

        // 滑动续期：剩余有效期不足默认有效期一半时自动向后顺延
        Instant halfThreshold = now.plusSeconds(DEFAULT_SESSION_SECONDS / 2L);
        if (session.getExpiresAt().isBefore(halfThreshold)) {
            Instant extended = now.plusSeconds(DEFAULT_SESSION_SECONDS);
            authSessionMapper.extendExpiry(session.getId(), extended);
        }

        return new AuthContext(toAuthUser(user), session.getId());
    }

    /**
     * 在服务边界实时复核指定用户与会话是否依然有效。
     */
    public AuthUser verifyActiveSessionUser(String userId, String sessionId) {
        if (userId == null || sessionId == null) {
            return null;
        }
        Instant now = clock.instant();
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, sessionId)
                        .eq(AuthSessionEntity::getUserId, userId)
                        .isNull(AuthSessionEntity::getRevokedTime)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            return null;
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, userId)
                        .eq(UserEntity::getStatus, "active")
                        .isNull(UserEntity::getDeletedTime));
        return user != null ? toAuthUser(user) : null;
    }

    /**
     * 本地应急账号邮箱密码登录；未知账号或非本地账号均执行 dummyHash 防时序枚举。
     */
    public IssuedAuthResult login(
            String email, String password, boolean rememberMe, String clientKey) {
        String normalizedClient = normalizeClientKey(clientKey);
        String emailKey = normalizeEmailKeyForLimit(email);
        String ipKey = "login:ip:" + normalizedClient;
        String accountKey = "login:account:" + AuthModels.sha256Hex(emailKey);

        if (!rateLimiter.consume(ipKey, 30, RATE_LIMIT_WINDOW)) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited");
        }
        if (!rateLimiter.consume(accountKey, 5, RATE_LIMIT_WINDOW)) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited");
        }
        if (password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }

        String normalizedEmail;
        try {
            normalizedEmail = normalizeEmail(email);
        } catch (DomainException e) {
            passwordHasher.verifyPassword(password, passwordHasher.getDummyHash());
            throw new DomainException(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }

        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getEmail, normalizedEmail)
                        .isNull(UserEntity::getDeletedTime));
        if (user == null
                || !"local".equals(user.getAuthProvider())
                || user.getPasswordHash() == null) {
            passwordHasher.verifyPassword(password, passwordHasher.getDummyHash());
            throw new DomainException(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }

        boolean matches = passwordHasher.verifyPassword(password, user.getPasswordHash());
        if (!matches || !"active".equals(user.getStatus())) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }

        rateLimiter.reset(accountKey);
        int ttlSeconds = rememberMe ? REMEMBER_SESSION_SECONDS : DEFAULT_SESSION_SECONDS;
        return issueSessionForUser(user, ttlSeconds);
    }

    /**
     * 幂等撤销当前会话 Token。
     */
    public void logout(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LENGTH) {
            return;
        }
        authSessionMapper.revokeByTokenHash(AuthModels.sha256Hex(token), clock.instant());
    }

    /**
     * 校验站内回跳路径并签发一次性 OAuth state，返回飞书授权跳转地址。
     */
    public String buildFeishuAuthorizeUrl(String returnTo) {
        if (!isFeishuEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }
        String safeReturnTo = OAuthStateStore.validateSafeReturnTo(returnTo);
        String state = oauthStateStore.issue("feishu", safeReturnTo);
        return feishuClient.buildAuthorizeUrl(state);
    }

    /**
     * 原子消费一次性 state、换取飞书用户身份、同步本地记录并签发会话。
     */
    public FeishuCallbackResult handleFeishuCallback(String code, String state) {
        if (!isFeishuEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_oauth_callback");
        }

        // 先原子消费 state，防止上游失败时存在重放窗口
        OAuthStateStore.StatePayload payload = oauthStateStore.consume(state, "feishu");
        if (payload == null) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_oauth_state");
        }
        String safeReturnTo = OAuthStateStore.validateSafeReturnTo(payload.returnTo());

        FeishuUserIdentity identity = feishuClient.exchangeCodeForUser(code);
        Instant now = clock.instant();
        String rawToken = generateSessionToken();
        String tokenHash = AuthModels.sha256Hex(rawToken);
        Instant expiresAt = now.plusSeconds(DEFAULT_SESSION_SECONDS);

        // 使用编程式事务确保禁用账号的会话吊销操作能正常提交，不被异常回滚
        UserEntity syncedUser = transactionTemplate.execute(status -> {
            UserEntity existing = findFeishuUserForUpdate(identity.unionId(), identity.openId());
            if (existing != null) {
                if (!"active".equals(existing.getStatus())
                        || existing.getDeletedTime() != null
                        || !"feishu".equals(existing.getAuthProvider())) {
                    authSessionMapper.revokeAllByUserId(existing.getId(), now);
                    return null;
                }
                if (identity.unionId() != null) {
                    existing.setExternalUnionId(identity.unionId());
                }
                if (identity.openId() != null) {
                    existing.setExternalOpenId(identity.openId());
                }
                String safeName = normalizeOptionalDisplayName(identity.name());
                if (safeName != null) {
                    existing.setDisplayName(safeName);
                }
                String safeEmail = normalizeOptionalEmail(identity.email());
                if (safeEmail != null && !isEmailUsedByOther(safeEmail, existing.getId())) {
                    existing.setEmail(safeEmail);
                }
                if (identity.avatarUrl() != null) {
                    existing.setAvatarUrl(identity.avatarUrl());
                }
                if (identity.employeeNo() != null) {
                    existing.setEmployeeNo(identity.employeeNo());
                }
                if (identity.jobTitle() != null) {
                    existing.setJobTitle(identity.jobTitle());
                }
                existing.setLastSyncedAt(now);
                existing.setUpdatedAt(now);
                userMapper.updateById(existing);
                insertSession(existing.getId(), tokenHash, now, expiresAt);
                return existing;
            }

            String safeEmail = normalizeOptionalEmail(identity.email());
            if (safeEmail != null && isEmailUsedByOther(safeEmail, null)) {
                safeEmail = null;
            }
            UserEntity created = new UserEntity();
            created.setId(Ids.newId("usr"));
            created.setEmail(safeEmail);
            created.setDisplayName(normalizeOptionalDisplayName(identity.name()));
            created.setStatus("active");
            created.setRole(UserRole.MEMBER.value());
            created.setAuthProvider("feishu");
            created.setExternalUnionId(identity.unionId());
            created.setExternalOpenId(identity.openId());
            created.setEmployeeNo(identity.employeeNo());
            created.setAvatarUrl(identity.avatarUrl());
            created.setJobTitle(identity.jobTitle());
            created.setLastSyncedAt(now);
            created.setCreatedAt(now);
            created.setUpdatedAt(now);
            userMapper.insert(created);
            insertSession(created.getId(), tokenHash, now, expiresAt);
            return created;
        });

        if (syncedUser == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "user_disabled");
        }
        IssuedAuthResult issued = new IssuedAuthResult(
                toAuthUser(syncedUser), rawToken, expiresAt, DEFAULT_SESSION_SECONDS);
        return new FeishuCallbackResult(issued, safeReturnTo);
    }

    /**
     * 获取当前登录用户的安全资料与组织归属。
     */
    public UserResponse getMe(AuthContext auth) {
        UserOrgMembership membership = orgService.getUserOrgMembership(auth.user().id());
        return toUserResponse(auth.user(), membership);
    }

    /**
     * 更新当前用户显示名并在事务边界复核会话有效性。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserResponse updateMe(AuthContext auth, String displayName) {
        String normalizedName = normalizeDisplayName(displayName);
        AuthUser verified = verifyActiveSessionUser(auth.user().id(), auth.sessionId());
        if (verified == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
        }
        UserEntity user = userMapper.selectByIdForUpdate(auth.user().id());
        if (user == null || !"active".equals(user.getStatus())) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
        }
        user.setDisplayName(normalizedName);
        user.setUpdatedAt(clock.instant());
        userMapper.updateById(user);
        UserOrgMembership membership = orgService.getUserOrgMembership(user.getId());
        return toUserResponse(toAuthUser(user), membership);
    }

    /**
     * 仅允许本地密码账号修改密码，并撤销其他设备会话。
     */
    @Transactional(rollbackFor = Exception.class)
    public void changePassword(AuthContext auth, String currentPassword, String newPassword) {
        UserEntity user = userMapper.selectByIdForUpdate(auth.user().id());
        if (user == null || !"active".equals(user.getStatus())) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
        }
        if (!"local".equals(user.getAuthProvider()) || user.getPasswordHash() == null) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "password_change_not_supported");
        }

        String rateLimitKey = "change_password:user:" + user.getId();
        if (!rateLimiter.consume(rateLimitKey, 5, RATE_LIMIT_WINDOW)) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited");
        }
        if (currentPassword == null
                || currentPassword.isEmpty()
                || currentPassword.length() > MAX_PASSWORD_LENGTH
                || !passwordHasher.verifyPassword(currentPassword, user.getPasswordHash())) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "current_password_invalid");
        }
        validatePassword(newPassword);
        Instant now = clock.instant();
        user.setPasswordHash(passwordHasher.hashPassword(newPassword));
        user.setUpdatedAt(now);
        userMapper.updateById(user);
        authSessionMapper.revokeOtherSessions(user.getId(), auth.sessionId(), now);
        try {
            rateLimiter.reset(rateLimitKey);
        } catch (DomainException ignored) {
            // 改密已提交成功，限流重置失败不影响主流程
        }
    }

    /**
     * 返回非生产 Mock 模式下的可用测试账号列表。
     */
    public MockUserListResponse listMockUsers() {
        if (!isMockEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "auth_mock_not_enabled");
        }
        List<OrgUserResponse> users = orgService.listActiveMockUsers();
        List<MockUserResponse> items = users.stream()
                .map(u -> new MockUserResponse(
                        u.id(),
                        u.displayName(),
                        u.email(),
                        u.role(),
                        u.employeeNo(),
                        u.jobTitle(),
                        u.avatarUrl(),
                        u.departments(),
                        u.managedDepartmentIds()))
                .toList();
        return new MockUserListResponse(items);
    }

    /**
     * 非生产 Mock 快捷登录：校验目标为活跃 Mock 账号后签发真实服务端会话。
     */
    public IssuedAuthResult mockLogin(String userId) {
        if (!isMockEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "auth_mock_not_enabled");
        }
        String cleanedId = userId != null ? userId.trim() : "";
        if (cleanedId.isEmpty()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mock_user_not_found");
        }
        UserEntity user = userMapper.selectById(cleanedId);
        if (user == null
                || !"mock".equals(user.getAuthProvider())
                || user.getDeletedTime() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mock_user_not_found");
        }
        if (!"active".equals(user.getStatus())) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }
        return issueSessionForUser(user, DEFAULT_SESSION_SECONDS);
    }

    /**
     * 离线运维 CLI 专用：幂等创建或重置本地应急 super_admin 账号（重置密码时自动撤销其全部历史会话）。
     */
    @Transactional(rollbackFor = Exception.class)
    public BootstrapSuperAdminResult bootstrapSuperAdmin(
            String email, String password, String displayName) {
        String normalizedEmail = normalizeEmail(email);
        validatePassword(password);
        String normalizedDisplayName = normalizeDisplayName(displayName);
        String passwordHash = passwordHasher.hashPassword(password);
        Instant now = clock.instant();

        // 加行锁查询同邮箱未删除账号，防止并发初始化产生竞态
        UserEntity existing = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getEmail, normalizedEmail)
                        .isNull(UserEntity::getDeletedTime)
                        .last("LIMIT 1 FOR UPDATE"));
        if (existing != null) {
            if (!"local".equals(existing.getAuthProvider())) {
                throw new DomainException(HttpStatus.CONFLICT, "admin_promotion_unavailable");
            }
            existing.setPasswordHash(passwordHash);
            existing.setRole(UserRole.SUPER_ADMIN.value());
            existing.setStatus("active");
            if (normalizedDisplayName != null) {
                existing.setDisplayName(normalizedDisplayName);
            } else if (existing.getDisplayName() == null || existing.getDisplayName().isBlank()) {
                existing.setDisplayName("Super Admin");
            }
            existing.setUpdatedAt(now);
            userMapper.updateById(existing);
            // 应急重置密码后强制吊销全部既有会话
            authSessionMapper.revokeAllByUserId(existing.getId(), now);
            return new BootstrapSuperAdminResult(toAuthUser(existing), false);
        }

        UserEntity created = new UserEntity();
        created.setId(Ids.newId("usr"));
        created.setEmail(normalizedEmail);
        created.setPasswordHash(passwordHash);
        created.setDisplayName(normalizedDisplayName != null ? normalizedDisplayName : "Super Admin");
        created.setStatus("active");
        created.setRole(UserRole.SUPER_ADMIN.value());
        created.setAuthProvider("local");
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        userMapper.insert(created);
        return new BootstrapSuperAdminResult(toAuthUser(created), true);
    }

    /**
     * 离线运维 CLI 专用：按邮箱或用户 ID 将已有活跃未删除账号提权为 super_admin。
     */
    @Transactional(rollbackFor = Exception.class)
    public AuthUser promoteAdmin(String email, String userId) {
        String trimmedUserId = userId != null ? userId.strip() : "";
        String trimmedEmail = email != null ? email.strip() : "";
        if (trimmedUserId.isEmpty() && trimmedEmail.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "email_or_user_id_required");
        }

        UserEntity user;
        if (!trimmedUserId.isEmpty()) {
            user = userMapper.selectByIdForUpdate(trimmedUserId);
        } else {
            String normalizedEmail;
            try {
                normalizedEmail = normalizeEmail(trimmedEmail);
            } catch (DomainException e) {
                throw new DomainException(HttpStatus.CONFLICT, "admin_promotion_unavailable");
            }
            user = userMapper.selectOne(
                    new LambdaQueryWrapper<UserEntity>()
                            .eq(UserEntity::getEmail, normalizedEmail)
                            .isNull(UserEntity::getDeletedTime)
                            .last("LIMIT 1 FOR UPDATE"));
        }

        if (user == null || !"active".equals(user.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "admin_promotion_unavailable");
        }
        user.setRole(UserRole.SUPER_ADMIN.value());
        user.setUpdatedAt(clock.instant());
        userMapper.updateById(user);
        return toAuthUser(user);
    }

    public UserResponse toUserResponse(AuthUser user, UserOrgMembership membership) {
        return new UserResponse(
                user.id(),
                user.email(),
                user.displayName(),
                user.createdAt(),
                user.role(),
                user.authProvider(),
                null,
                user.jobTitle(),
                user.avatarUrl(),
                membership.departments(),
                membership.managedDepartmentIds());
    }

    private IssuedAuthResult issueSessionForUser(UserEntity user, int ttlSeconds) {
        Instant now = clock.instant();
        String rawToken = generateSessionToken();
        String tokenHash = AuthModels.sha256Hex(rawToken);
        Instant expiresAt = now.plusSeconds(ttlSeconds);
        insertSession(user.getId(), tokenHash, now, expiresAt);
        return new IssuedAuthResult(toAuthUser(user), rawToken, expiresAt, ttlSeconds);
    }

    private void insertSession(String userId, String tokenHash, Instant now, Instant expiresAt) {
        AuthSessionEntity session = new AuthSessionEntity();
        session.setId(Ids.newId("ses"));
        session.setUserId(userId);
        session.setTokenHash(tokenHash);
        session.setExpiresAt(expiresAt);
        session.setRevokedTime(null);
        session.setCreatedAt(now);
        authSessionMapper.insert(session);
    }

    private UserEntity findFeishuUserForUpdate(String unionId, String openId) {
        UserEntity row = null;
        if (unionId != null) {
            row = userMapper.selectOne(
                    new LambdaQueryWrapper<UserEntity>()
                            .eq(UserEntity::getExternalUnionId, unionId)
                            .orderByAsc(UserEntity::getCreatedAt)
                            .last("LIMIT 1 FOR UPDATE"));
        }
        if (row == null && openId != null) {
            row = userMapper.selectOne(
                    new LambdaQueryWrapper<UserEntity>()
                            .eq(UserEntity::getExternalOpenId, openId)
                            .orderByAsc(UserEntity::getCreatedAt)
                            .last("LIMIT 1 FOR UPDATE"));
        }
        return row;
    }

    private boolean isEmailUsedByOther(String email, String excludeUserId) {
        LambdaQueryWrapper<UserEntity> query = new LambdaQueryWrapper<UserEntity>()
                .eq(UserEntity::getEmail, email)
                .isNull(UserEntity::getDeletedTime);
        if (excludeUserId != null) {
            query.ne(UserEntity::getId, excludeUserId);
        }
        Long count = userMapper.selectCount(query);
        return count != null && count > 0;
    }

    private String generateSessionToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static AuthUser toAuthUser(UserEntity user) {
        return new AuthUser(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getStatus(),
                UserRole.fromValue(user.getRole()),
                user.getAuthProvider(),
                user.getAvatarUrl(),
                user.getJobTitle(),
                user.getCreatedAt(),
                user.getUpdatedAt());
    }

    private static String normalizeEmail(String email) {
        if (email == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_email");
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > MAX_EMAIL_LENGTH || !candidate.contains("@")) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_email");
        }
        return candidate;
    }

    private static String normalizeOptionalEmail(String email) {
        if (email == null) {
            return null;
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > MAX_EMAIL_LENGTH || !candidate.contains("@")) {
            return null;
        }
        return candidate;
    }

    private static String normalizeEmailKeyForLimit(String email) {
        if (email == null) {
            return "empty";
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty()) {
            return "empty";
        }
        return candidate.length() > MAX_EMAIL_LENGTH
                ? candidate.substring(0, MAX_EMAIL_LENGTH)
                : candidate;
    }

    private static void validatePassword(String password) {
        if (password == null
                || password.length() < MIN_PASSWORD_LENGTH
                || password.length() > MAX_PASSWORD_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "password_invalid");
        }
    }

    private static String normalizeDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        String normalized = displayName.strip();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "display_name_invalid");
        }
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "display_name_invalid");
            }
            i += Character.charCount(cp);
        }
        return normalized;
    }

    private static String normalizeOptionalDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < displayName.length(); ) {
            int cp = displayName.codePointAt(i);
            if (Character.getType(cp) != Character.CONTROL) {
                sb.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        String sanitized = sb.toString().strip();
        if (sanitized.isEmpty()) {
            return null;
        }
        return sanitized.length() > MAX_DISPLAY_NAME_LENGTH
                ? sanitized.substring(0, MAX_DISPLAY_NAME_LENGTH)
                : sanitized;
    }

    private static String normalizeClientKey(String clientKey) {
        if (clientKey == null || clientKey.isBlank()) {
            return "unknown";
        }
        String trimmed = clientKey.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }
}
