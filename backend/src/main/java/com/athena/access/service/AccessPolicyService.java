package com.athena.access.service;

import com.athena.access.entity.ResourceVisibilityGrantEntity;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.common.Ids;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 统一三层权限引擎应用服务：实时鉴权、可读资源过滤与可见性配置校验。
 */
@Service
public class AccessPolicyService {

    public static final String SNAPSHOT_EVICT_CHANNEL = "athena:access:snapshot:evict";
    public static final String EVICT_ALL_TOKEN = "*";

    private static final Logger log = LoggerFactory.getLogger(AccessPolicyService.class);

    static final Duration DEFAULT_SNAPSHOT_CACHE_TTL = Duration.ofSeconds(30);
    static final long DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS = 10_000L;
    static final int DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES = 10_000;
    static final Duration DEFAULT_SNAPSHOT_CACHE_MISS_TTL = Duration.ofSeconds(5);

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final ResourceVisibilityGrantMapper grantMapper;
    private final Clock clock;
    private final SnapshotCache snapshotCache;
    private final BiConsumer<String, String> evictionPublisher;

    public AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                grantMapper,
                clock,
                new SnapshotCache(
                        clock,
                        DEFAULT_SNAPSHOT_CACHE_TTL.toMillis(),
                        DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS,
                        DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES),
                null);
    }

    @Autowired
    public AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                grantMapper,
                clock,
                new SnapshotCache(
                        clock,
                        DEFAULT_SNAPSHOT_CACHE_TTL.toMillis(),
                        DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS,
                        DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES),
                createRedisEvictionPublisher(
                        redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null));
    }

    AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock,
            SnapshotCache snapshotCache) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                grantMapper,
                clock,
                snapshotCache,
                null);
    }

    AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock,
            SnapshotCache snapshotCache,
            BiConsumer<String, String> evictionPublisher) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.grantMapper = grantMapper;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.snapshotCache = Objects.requireNonNull(snapshotCache, "snapshotCache");
        this.evictionPublisher = evictionPublisher;
    }

    private static BiConsumer<String, String> createRedisEvictionPublisher(
            StringRedisTemplate redisTemplate) {
        if (redisTemplate == null) {
            return null;
        }
        return redisTemplate::convertAndSend;
    }

    /**
     * 读取用户的角色、启用状态、活跃祖先部门与管辖子树（带短 TTL + 随机抖动本地缓存，
     * 同一用户并发未命中时合并为一次数据库加载，空结果以短 TTL 占位缓存）。
     */
    public UserAccessSnapshot getUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return snapshotCache.get(userId.trim(), this::loadUserSnapshotFromDb);
    }

    /**
     * 构造与 {@link #evaluateCanRead} 同语义的 SQL 下推条件；用户不存在或已停用时返回 null。
     */
    public ReadableResourceCriteria readableResourceCriteria(String userId) {
        return ReadableResourceCriteria.fromSnapshot(getUserSnapshot(userId));
    }

    /**
     * 主动失效指定用户的权限快照缓存，并在启用 Redis 时通过 Pub/Sub 广播至其余实例。
     */
    public void evictUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String normalized = userId.trim();
        evictLocalUserSnapshot(normalized);
        publishEviction(normalized);
    }

    /**
     * 仅失效本机 JVM 内指定用户的权限快照缓存（供 Redis Pub/Sub 订阅回调使用，避免循环广播）。
     */
    public void evictLocalUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        snapshotCache.evict(userId.trim());
    }

    /**
     * 主动清空全部用户的权限快照缓存（用于部门树变动、批量组织同步等场景），并广播至其余实例。
     */
    public void evictAllUserSnapshots() {
        evictLocalAllUserSnapshots();
        publishEviction(EVICT_ALL_TOKEN);
    }

    /**
     * 返回当前实例权限快照缓存的命中、未命中、淘汰与主动失效次数以及当前条目数。
     */
    public SnapshotCacheStats getSnapshotCacheStats() {
        return snapshotCache.stats();
    }

    /**
     * 仅清空本机 JVM 内全部用户的权限快照缓存（供 Redis Pub/Sub 订阅回调使用，避免循环广播）。
     */
    public void evictLocalAllUserSnapshots() {
        snapshotCache.clear();
    }

    /**
     * 在当前事务提交后失效指定用户的权限快照缓存（无活跃事务时立即执行）。
     */
    public void evictUserSnapshotAfterCommit(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        runAfterCommit(() -> evictUserSnapshot(userId));
    }

    /**
     * 在当前事务提交后清空全部用户的权限快照缓存（无活跃事务时立即执行）。
     */
    public void evictAllUserSnapshotsAfterCommit() {
        runAfterCommit(this::evictAllUserSnapshots);
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
            return;
        }
        action.run();
    }

    private void publishEviction(String payload) {
        if (evictionPublisher == null) {
            return;
        }
        try {
            evictionPublisher.accept(SNAPSHOT_EVICT_CHANNEL, payload);
        } catch (Exception e) {
            log.warn("access_snapshot_evict_publish_failed payload={} err={}", payload, e.getMessage());
        }
    }

    @SuppressWarnings("null")
    private UserAccessSnapshot loadUserSnapshotFromDb(String normalizedUserId) {
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, normalizedUserId)
                        .isNull(UserEntity::getDeletedAt));
        if (user == null) {
            return null;
        }

        UserRole role = user.getRole();
        if (user.getStatus() != UserStatus.ACTIVE) {
            return new UserAccessSnapshot(
                    user.getId(), role, false, Set.of(), Set.of(), Set.of(), Set.of());
        }

        DepartmentMembership membership = loadDepartmentMembership(user.getId());
        ManagedDepartmentScope managed = role == UserRole.DEPT_ADMIN
                ? loadManagedDepartmentScopes(user.getId())
                : ManagedDepartmentScope.EMPTY;

        return new UserAccessSnapshot(
                user.getId(),
                role,
                true,
                Collections.unmodifiableSet(membership.directIds()),
                Collections.unmodifiableSet(membership.ancestorIds()),
                Collections.unmodifiableSet(managed.managedIds()),
                Collections.unmodifiableSet(managed.subtreeManagedIds()));
    }

    /**
     * 实时判定用户对目标资源是否拥有读权限。
     */
    public boolean canReadTarget(String userId, ResourceAccessTarget target) {
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return canReadTarget(snapshot, target);
    }

    /**
     * 复用已有权限快照判定读权限。
     */
    public boolean canReadTarget(UserAccessSnapshot snapshot, ResourceAccessTarget target) {
        if (snapshot == null || !snapshot.isActive() || target == null) {
            return false;
        }
        if (target.visibilityScope() != VisibilityScope.DEPARTMENT
                && target.visibilityScope() != VisibilityScope.RESTRICTED) {
            return evaluateCanRead(snapshot, target, List.of(), Set.of());
        }
        if (target.visibilityScope() == VisibilityScope.DEPARTMENT
                && snapshot.role() == UserRole.SUPER_ADMIN) {
            return evaluateCanRead(snapshot, target, List.of(), Set.of());
        }
        List<VisibilityGrant> grants = listGrants(target.resourceType(), target.resourceId());
        Set<String> activeDeptIds = loadActiveGrantDepartmentIds(grants);
        return evaluateCanRead(snapshot, target, grants, activeDeptIds);
    }

    /**
     * 批量实时过滤当前用户拥有读权限的资源目标列表。
     */
    public List<ResourceAccessTarget> filterReadableTargets(
            String userId,
            ResourceType resourceType,
            List<ResourceAccessTarget> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        if (snapshot == null || !snapshot.isActive()) {
            return List.of();
        }
        List<String> grantResourceIds = new ArrayList<>();
        for (ResourceAccessTarget target : candidates) {
            if (target.visibilityScope() == VisibilityScope.DEPARTMENT
                    || target.visibilityScope() == VisibilityScope.RESTRICTED) {
                grantResourceIds.add(target.resourceId());
            }
        }
        Map<String, List<VisibilityGrant>> grantsMap = grantResourceIds.isEmpty()
                ? Map.of()
                : listGrantsForResources(resourceType, grantResourceIds);
        List<VisibilityGrant> allGrants = new ArrayList<>();
        for (List<VisibilityGrant> list : grantsMap.values()) {
            allGrants.addAll(list);
        }
        Set<String> activeDeptIds = loadActiveGrantDepartmentIds(allGrants);

        List<ResourceAccessTarget> readable = new ArrayList<>();
        for (ResourceAccessTarget target : candidates) {
            List<VisibilityGrant> grants = grantsMap.getOrDefault(target.resourceId(), List.of());
            if (evaluateCanRead(snapshot, target, grants, activeDeptIds)) {
                readable.add(target);
            }
        }
        return readable;
    }

    public boolean canCreateResource(
            String userId,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerDepartmentId) {
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return evaluateCanManage(
                snapshot, resourceType, visibilityScope, userId, ownerDepartmentId);
    }

    public boolean canManageResource(String userId, ResourceAccessTarget target) {
        if (target == null) {
            return false;
        }
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return evaluateCanManage(
                snapshot,
                target.resourceType(),
                target.visibilityScope(),
                target.ownerId(),
                target.ownerDepartmentId());
    }

    /**
     * 404/403 安全边界：不可读时按 notFoundCode 抛出 404（防止探测他人私有资源存在性）。
     */
    public void requireReadableOrNotFound(
            String userId,
            ResourceAccessTarget target,
            String notFoundCode) {
        if (target == null || !canReadTarget(userId, target)) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
    }

    /**
     * 404/403 安全边界：不可读抛 404，可读但无管理权限抛 403 permission_denied。
     */
    public void requireManageable(
            String userId,
            ResourceAccessTarget target,
            String notFoundCode) {
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        if (evaluateCanManage(
                snapshot,
                target.resourceType(),
                target.visibilityScope(),
                target.ownerId(),
                target.ownerDepartmentId())) {
            return;
        }
        if (!canReadTarget(snapshot, target)) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
    }

    /**
     * 集中校验可见范围、归属部门、管理权限与授权清单，并按需生成默认部门授权。
     */
    public ResolvedVisibilityConfig resolveAndValidateVisibility(
            String userId,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantInput> visibilityGrants,
            boolean forCreate,
            ResourceAccessTarget existingTarget,
            boolean preserveExistingGrantsWhenNone) {
        String normalizedDept = (ownerDepartmentId != null && !ownerDepartmentId.isBlank())
                ? ownerDepartmentId.trim()
                : null;
        validateScopePreconditions(
                resourceType, visibilityScope, normalizedDept, visibilityGrants);

        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        requireManagePermission(
                snapshot, resourceType, visibilityScope, userId, normalizedDept, forCreate, existingTarget);

        if (visibilityScope == VisibilityScope.RESTRICTED) {
            return resolveRestrictedVisibility(
                    snapshot, visibilityGrants, forCreate, existingTarget, preserveExistingGrantsWhenNone);
        }
        if (visibilityScope != VisibilityScope.DEPARTMENT) {
            return new ResolvedVisibilityConfig(visibilityScope, null, List.of());
        }
        if (!listActiveDepartmentIds(List.of(normalizedDept)).contains(normalizedDept)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_found");
        }
        if (visibilityGrants == null) {
            return resolveDefaultDepartmentGrants(
                    snapshot, normalizedDept, forCreate, existingTarget, preserveExistingGrantsWhenNone);
        }
        ValidatedExplicitGrants validated = validateExplicitGrants(snapshot, visibilityGrants);
        ensureAllDepartmentsActive(validated.departmentIdsToVerify());
        ensureUsersActiveAndAuthorized(snapshot, validated.userIdsToVerify());
        return new ResolvedVisibilityConfig(
                visibilityScope, normalizedDept, validated.normalized());
    }

    private static final int GRANT_WRITE_BATCH_SIZE = 200;

    @Transactional(rollbackFor = Exception.class)
    public List<VisibilityGrant> replaceResourceGrants(
            ResourceType resourceType,
            String resourceId,
            List<VisibilityGrantInput> grants) {
        deleteResourceGrants(resourceType, resourceId);
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        Instant now = Instant.now(clock);
        List<ResourceVisibilityGrantEntity> entities = new ArrayList<>(grants.size());
        List<VisibilityGrant> saved = new ArrayList<>(grants.size());
        for (VisibilityGrantInput input : grants) {
            ResourceVisibilityGrantEntity entity = new ResourceVisibilityGrantEntity();
            entity.setId(Ids.newId("rvg"));
            entity.setResourceType(resourceType);
            entity.setResourceId(resourceId);
            entity.setTargetType(input.targetType());
            entity.setTargetId(input.targetId());
            entity.setIncludeSubdepartments(input.includeSubdepartments());
            entity.setCreatedAt(now);
            entities.add(entity);
            saved.add(toModel(entity));
        }
        for (int start = 0; start < entities.size(); start += GRANT_WRITE_BATCH_SIZE) {
            int end = Math.min(start + GRANT_WRITE_BATCH_SIZE, entities.size());
            grantMapper.insertBatch(entities.subList(start, end));
        }
        return enrichGrantUserLabels(saved);
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public void deleteResourceGrants(ResourceType resourceType, String resourceId) {
        grantMapper.delete(
                new LambdaQueryWrapper<ResourceVisibilityGrantEntity>()
                        .eq(ResourceVisibilityGrantEntity::getResourceType, resourceType)
                        .eq(ResourceVisibilityGrantEntity::getResourceId, resourceId));
    }

    public List<VisibilityGrant> listGrants(ResourceType resourceType, String resourceId) {
        return listGrantsForResources(resourceType, List.of(resourceId))
                .getOrDefault(resourceId, List.of());
    }

    @SuppressWarnings("null")
    public Map<String, List<VisibilityGrant>> listGrantsForResources(
            ResourceType resourceType,
            Collection<String> resourceIds) {
        if (resourceIds == null || resourceIds.isEmpty()) {
            return Map.of();
        }
        List<ResourceVisibilityGrantEntity> rows = grantMapper.selectList(
                new LambdaQueryWrapper<ResourceVisibilityGrantEntity>()
                        .eq(ResourceVisibilityGrantEntity::getResourceType, resourceType)
                        .in(ResourceVisibilityGrantEntity::getResourceId, resourceIds));
        List<VisibilityGrant> models = enrichGrantUserLabels(rows.stream().map(AccessPolicyService::toModel).toList());
        Map<String, List<VisibilityGrant>> result = new LinkedHashMap<>();
        for (VisibilityGrant grant : models) {
            result.computeIfAbsent(grant.resourceId(), k -> new ArrayList<>()).add(grant);
        }
        return result;
    }

    /**
     * 从规范物化路径 /&lt;root_id&gt;/.../&lt;self_id&gt;/ 解析去重后的全部部门 ID。
     */
    public static List<String> parseDepartmentPathIds(String path) {
        if (path == null || path.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                unique.add(segment);
            }
        }
        return new ArrayList<>(unique);
    }

    /**
     * 判定指定用户实时快照是否对目标资源拥有读权限。
     *
     * <p>
     * 权限边界：
     * 1. 停用或不存在用户一律拒绝；
     * 2. personal 仅 owner 本人可读，超级管理员亦不可越权查看他人私有资产；
     * 3. company 对全体活跃登录用户开放；
     * 4. department 按 super_admin、管辖该归属部门的 dept_admin、或命中有效 grants 放行。
     */
    public static boolean evaluateCanRead(
            UserAccessSnapshot snapshot,
            ResourceAccessTarget target,
            List<VisibilityGrant> grants,
            Set<String> activeGrantDepartmentIds) {
        if (snapshot == null || !snapshot.isActive() || target == null) {
            return false;
        }
        if (target.visibilityScope() == VisibilityScope.PERSONAL) {
            return target.ownerId() != null && target.ownerId().equals(snapshot.userId());
        }
        if (target.visibilityScope() == VisibilityScope.COMPANY) {
            return true;
        }
        if (target.visibilityScope() == VisibilityScope.RESTRICTED) {
            return matchesAnyGrant(snapshot, grants, activeGrantDepartmentIds);
        }
        if (snapshot.role() == UserRole.SUPER_ADMIN) {
            return true;
        }
        if (snapshot.role() == UserRole.DEPT_ADMIN
                && target.ownerDepartmentId() != null
                && snapshot.managedDepartmentIds().contains(target.ownerDepartmentId())) {
            return true;
        }
        return matchesAnyGrant(snapshot, grants, activeGrantDepartmentIds);
    }

    /**
     * 判定指定用户是否拥有目标资源的创建/写/管理权限。
     */
    public static boolean evaluateCanManage(
            UserAccessSnapshot snapshot,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerId,
            String ownerDepartmentId) {
        if (snapshot == null || !snapshot.isActive() || resourceType == null || visibilityScope == null) {
            return false;
        }
        if (visibilityScope == VisibilityScope.PERSONAL) {
            if (!resourceType.supportsPersonalScope()) {
                return false;
            }
            return ownerId != null && ownerId.equals(snapshot.userId());
        }
        if (visibilityScope == VisibilityScope.COMPANY
                || visibilityScope == VisibilityScope.RESTRICTED) {
            return snapshot.role() == UserRole.SUPER_ADMIN;
        }
        if (snapshot.role() == UserRole.SUPER_ADMIN) {
            return true;
        }
        if (snapshot.role() == UserRole.DEPT_ADMIN) {
            return resourceType.isDeptAdminManageable()
                    && ownerDepartmentId != null
                    && snapshot.managedDepartmentIds().contains(ownerDepartmentId);
        }
        return false;
    }

    private static boolean matchesAnyGrant(
            UserAccessSnapshot snapshot,
            List<VisibilityGrant> grants,
            Set<String> activeGrantDepartmentIds) {
        if (grants == null || grants.isEmpty()) {
            return false;
        }
        for (VisibilityGrant grant : grants) {
            if (matchesGrant(snapshot, grant, activeGrantDepartmentIds)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesGrant(
            UserAccessSnapshot snapshot,
            VisibilityGrant grant,
            Set<String> activeGrantDepartmentIds) {
        if (grant.targetType() == GrantTargetType.DEPARTMENT) {
            return matchesDepartmentGrant(snapshot, grant, activeGrantDepartmentIds);
        }
        if (grant.targetType() == GrantTargetType.ROLE) {
            return grant.targetId().equals(snapshot.role().value());
        }
        if (grant.targetType() == GrantTargetType.USER) {
            return grant.targetId().equals(snapshot.userId());
        }
        return false;
    }

    private static boolean matchesDepartmentGrant(
            UserAccessSnapshot snapshot,
            VisibilityGrant grant,
            Set<String> activeGrantDepartmentIds) {
        // 被授权的目标部门已归档（非 active）时，该条授权自动失效
        if (activeGrantDepartmentIds == null
                || !activeGrantDepartmentIds.contains(grant.targetId())) {
            return false;
        }
        return grant.includeSubdepartments()
                ? snapshot.ancestorDepartmentIds().contains(grant.targetId())
                : snapshot.directDepartmentIds().contains(grant.targetId());
    }

    private static void validateScopePreconditions(
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String normalizedDept,
            List<VisibilityGrantInput> visibilityGrants) {
        if (visibilityScope == VisibilityScope.PERSONAL && !resourceType.supportsPersonalScope()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_scope_unsupported");
        }
        if (visibilityScope == VisibilityScope.DEPARTMENT) {
            if (normalizedDept == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_required");
            }
            return;
        }
        if (normalizedDept != null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_allowed");
        }
        if (visibilityScope == VisibilityScope.RESTRICTED) {
            return;
        }
        if (visibilityGrants != null && !visibilityGrants.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_not_allowed");
        }
    }

    private static void requireManagePermission(
            UserAccessSnapshot snapshot,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String userId,
            String normalizedDept,
            boolean forCreate,
            ResourceAccessTarget existingTarget) {
        if (snapshot == null || !snapshot.isActive()) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
        if (existingTarget != null
                && !evaluateCanManage(
                        snapshot,
                        existingTarget.resourceType(),
                        existingTarget.visibilityScope(),
                        existingTarget.ownerId(),
                        existingTarget.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
        String targetOwnerId = forCreate
                ? userId
                : (existingTarget != null ? existingTarget.ownerId() : userId);
        if (!evaluateCanManage(
                snapshot, resourceType, visibilityScope, targetOwnerId, normalizedDept)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
    }

    private static ResolvedVisibilityConfig resolveDefaultDepartmentGrants(
            UserAccessSnapshot snapshot,
            String normalizedDept,
            boolean forCreate,
            ResourceAccessTarget existingTarget,
            boolean preserveExistingGrantsWhenNone) {
        if (!forCreate
                && preserveExistingGrantsWhenNone
                && existingTarget != null
                && existingTarget.visibilityScope() == VisibilityScope.DEPARTMENT
                && normalizedDept.equals(existingTarget.ownerDepartmentId())) {
            return new ResolvedVisibilityConfig(VisibilityScope.DEPARTMENT, normalizedDept, null);
        }
        boolean defaultIncludeSub = snapshot.role() == UserRole.SUPER_ADMIN
                || snapshot.subtreeManagedDepartmentIds().contains(normalizedDept);
        VisibilityGrantInput defaultGrant = new VisibilityGrantInput(
                GrantTargetType.DEPARTMENT, normalizedDept, defaultIncludeSub);
        return new ResolvedVisibilityConfig(
                VisibilityScope.DEPARTMENT, normalizedDept, List.of(defaultGrant));
    }

    private ResolvedVisibilityConfig resolveRestrictedVisibility(
            UserAccessSnapshot snapshot,
            List<VisibilityGrantInput> visibilityGrants,
            boolean forCreate,
            ResourceAccessTarget existingTarget,
            boolean preserveExistingGrantsWhenNone) {
        if (visibilityGrants == null) {
            if (!forCreate
                    && preserveExistingGrantsWhenNone
                    && existingTarget != null
                    && existingTarget.visibilityScope() == VisibilityScope.RESTRICTED) {
                return new ResolvedVisibilityConfig(VisibilityScope.RESTRICTED, null, null);
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_required");
        }
        if (visibilityGrants.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_required");
        }
        ValidatedExplicitGrants validated = validateExplicitGrants(snapshot, visibilityGrants);
        ensureAllDepartmentsActive(validated.departmentIdsToVerify());
        ensureUsersActiveAndAuthorized(snapshot, validated.userIdsToVerify());
        return new ResolvedVisibilityConfig(
                VisibilityScope.RESTRICTED, null, validated.normalized());
    }

    private static ValidatedExplicitGrants validateExplicitGrants(
            UserAccessSnapshot snapshot,
            List<VisibilityGrantInput> grants) {
        Set<String> seen = new HashSet<>();
        List<VisibilityGrantInput> normalized = new ArrayList<>();
        List<String> deptIdsToCheck = new ArrayList<>();
        List<String> userIdsToCheck = new ArrayList<>();

        for (VisibilityGrantInput grant : grants) {
            if (grant == null || grant.targetType() == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_invalid");
            }
            String targetId = normalizeGrantTargetId(grant.targetId());
            if (!seen.add(grant.targetType().value() + ":" + targetId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_duplicate");
            }
            if (grant.targetType() == GrantTargetType.ROLE) {
                normalized.add(validateRoleGrant(snapshot, targetId));
            } else if (grant.targetType() == GrantTargetType.DEPARTMENT) {
                deptIdsToCheck.add(targetId);
                normalized.add(validateDepartmentGrant(snapshot, targetId, grant.includeSubdepartments()));
            } else if (grant.targetType() == GrantTargetType.USER) {
                userIdsToCheck.add(targetId);
                normalized.add(new VisibilityGrantInput(GrantTargetType.USER, targetId, false));
            }
        }
        return new ValidatedExplicitGrants(normalized, deptIdsToCheck, userIdsToCheck);
    }

    private static String normalizeGrantTargetId(String rawTargetId) {
        String targetId = rawTargetId != null ? rawTargetId.trim() : "";
        if (targetId.isEmpty() || targetId.length() > 64) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_target_invalid");
        }
        return targetId;
    }

    private static VisibilityGrantInput validateRoleGrant(
            UserAccessSnapshot snapshot, String targetId) {
        if (snapshot.role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
        }
        try {
            UserRole.fromValue(targetId);
        } catch (IllegalArgumentException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_role_invalid");
        }
        return new VisibilityGrantInput(GrantTargetType.ROLE, targetId, false);
    }

    private static VisibilityGrantInput validateDepartmentGrant(
            UserAccessSnapshot snapshot, String targetId, boolean includeSubdepartments) {
        if (snapshot.role() != UserRole.SUPER_ADMIN) {
            if (!snapshot.managedDepartmentIds().contains(targetId)) {
                throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
            }
            if (includeSubdepartments && !snapshot.subtreeManagedDepartmentIds().contains(targetId)) {
                throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
            }
        }
        return new VisibilityGrantInput(GrantTargetType.DEPARTMENT, targetId, includeSubdepartments);
    }

    @SuppressWarnings("null")
    private DepartmentMembership loadDepartmentMembership(String userId) {
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .eq(UserDepartmentEntity::getUserId, userId));
        Set<String> memberDeptIds = new LinkedHashSet<>();
        for (UserDepartmentEntity m : memberships) {
            memberDeptIds.add(m.getDepartmentId());
        }
        if (memberDeptIds.isEmpty()) {
            return DepartmentMembership.EMPTY;
        }

        List<DepartmentEntity> activeMemberDepts = listActiveDepartments(memberDeptIds);
        Set<String> directIds = new HashSet<>();
        Set<String> candidateAncestors = new HashSet<>();
        for (DepartmentEntity dept : activeMemberDepts) {
            directIds.add(dept.getId());
            candidateAncestors.add(dept.getId());
            candidateAncestors.addAll(parseDepartmentPathIds(dept.getPath()));
        }

        // 过滤掉路径上已被归档的上级部门，确保归档部门授权不再误匹配
        Set<String> ancestorIds = new HashSet<>(directIds);
        Set<String> extraAncestors = new HashSet<>(candidateAncestors);
        extraAncestors.removeAll(directIds);
        if (!extraAncestors.isEmpty()) {
            ancestorIds.addAll(listActiveDepartmentIds(extraAncestors));
        }
        return new DepartmentMembership(directIds, ancestorIds);
    }

    @SuppressWarnings("null")
    private ManagedDepartmentScope loadManagedDepartmentScopes(String userId) {
        List<DeptAdminScopeEntity> scopes = deptAdminScopeMapper.selectList(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .eq(DeptAdminScopeEntity::getUserId, userId));
        if (scopes.isEmpty()) {
            return ManagedDepartmentScope.EMPTY;
        }

        Map<String, Boolean> scopeFlags = new HashMap<>();
        for (DeptAdminScopeEntity scope : scopes) {
            scopeFlags.put(scope.getDepartmentId(), Boolean.TRUE.equals(scope.getIncludeSubdepartments()));
        }
        List<DepartmentEntity> activeScopedDepts = listActiveDepartments(scopeFlags.keySet());

        Set<String> managedIds = new HashSet<>();
        Set<String> subtreeManagedIds = new HashSet<>();
        List<String> subtreePaths = new ArrayList<>();
        for (DepartmentEntity dept : activeScopedDepts) {
            managedIds.add(dept.getId());
            if (Boolean.TRUE.equals(scopeFlags.get(dept.getId()))) {
                subtreeManagedIds.add(dept.getId());
                if (dept.getPath() != null && !dept.getPath().isEmpty()) {
                    subtreePaths.add(dept.getPath());
                }
            }
        }
        expandSubtreeManagedDepartments(subtreePaths, managedIds, subtreeManagedIds);
        return new ManagedDepartmentScope(managedIds, subtreeManagedIds);
    }

    @SuppressWarnings("null")
    private void expandSubtreeManagedDepartments(
            List<String> subtreePaths,
            Set<String> managedIds,
            Set<String> subtreeManagedIds) {
        List<String> prefixes = pruneRedundantPrefixes(subtreePaths);
        if (prefixes.isEmpty()) {
            return;
        }
        // 利用 departments(path varchar_pattern_ops) 前缀索引仅查询命中子树的活跃部门 ID
        LambdaQueryWrapper<DepartmentEntity> query = new LambdaQueryWrapper<DepartmentEntity>()
                .select(DepartmentEntity::getId)
                .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE)
                .and(wrapper -> {
                    for (int i = 0; i < prefixes.size(); i++) {
                        if (i > 0) {
                            wrapper.or();
                        }
                        wrapper.likeRight(DepartmentEntity::getPath, escapeLikePrefix(prefixes.get(i)));
                    }
                });
        List<DepartmentEntity> matched = departmentMapper.selectList(query);
        for (DepartmentEntity dept : matched) {
            managedIds.add(dept.getId());
            subtreeManagedIds.add(dept.getId());
        }
    }

    static List<String> pruneRedundantPrefixes(List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return List.of();
        }
        List<String> sorted = new ArrayList<>();
        for (String prefix : prefixes) {
            if (prefix != null && !prefix.isEmpty()) {
                sorted.add(prefix);
            }
        }
        if (sorted.isEmpty()) {
            return List.of();
        }
        sorted.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
        List<String> minimal = new ArrayList<>(sorted.size());
        for (String candidate : sorted) {
            boolean covered = false;
            for (String kept : minimal) {
                if (candidate.startsWith(kept)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                minimal.add(candidate);
            }
        }
        return minimal;
    }

    static String escapeLikePrefix(String prefix) {
        StringBuilder escaped = new StringBuilder(prefix.length() + 4);
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    private void ensureAllDepartmentsActive(List<String> deptIdsToCheck) {
        if (deptIdsToCheck.isEmpty()) {
            return;
        }
        Set<String> activeIds = listActiveDepartmentIds(deptIdsToCheck);
        for (String deptId : deptIdsToCheck) {
            if (!activeIds.contains(deptId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_department_not_found");
            }
        }
    }

    private Set<String> loadActiveGrantDepartmentIds(List<VisibilityGrant> grants) {
        if (grants == null || grants.isEmpty()) {
            return Set.of();
        }
        Set<String> deptIds = new HashSet<>();
        for (VisibilityGrant g : grants) {
            if (g.targetType() == GrantTargetType.DEPARTMENT) {
                deptIds.add(g.targetId());
            }
        }
        return deptIds.isEmpty() ? Set.of() : listActiveDepartmentIds(deptIds);
    }

    @SuppressWarnings("null")
    private List<DepartmentEntity> listActiveDepartments(Collection<String> deptIds) {
        if (deptIds == null || deptIds.isEmpty()) {
            return List.of();
        }
        return departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, deptIds)
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
    }

    private Set<String> listActiveDepartmentIds(Collection<String> deptIds) {
        List<DepartmentEntity> rows = listActiveDepartments(deptIds);
        Set<String> active = new HashSet<>(rows.size());
        for (DepartmentEntity row : rows) {
            active.add(row.getId());
        }
        return active;
    }

    @SuppressWarnings("null")
    private List<VisibilityGrant> enrichGrantUserLabels(List<VisibilityGrant> grants) {
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        Set<String> userIds = new LinkedHashSet<>();
        for (VisibilityGrant grant : grants) {
            if (grant.targetType() == GrantTargetType.USER && grant.targetId() != null) {
                userIds.add(grant.targetId());
            }
        }
        if (userIds.isEmpty()) {
            return grants;
        }
        List<UserEntity> users = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .in(UserEntity::getId, userIds));
        Map<String, UserEntity> byId = new HashMap<>(users.size());
        for (UserEntity user : users) {
            byId.put(user.getId(), user);
        }
        List<VisibilityGrant> enriched = new ArrayList<>(grants.size());
        for (VisibilityGrant grant : grants) {
            if (grant.targetType() != GrantTargetType.USER) {
                enriched.add(grant);
                continue;
            }
            UserEntity user = byId.get(grant.targetId());
            if (user == null) {
                enriched.add(grant);
                continue;
            }
            String label = user.getDisplayName() != null && !user.getDisplayName().isBlank()
                    ? user.getDisplayName()
                    : user.getEmail();
            String sublabel = user.getEmployeeNo() != null && !user.getEmployeeNo().isBlank()
                    ? user.getEmployeeNo()
                    : user.getEmail();
            enriched.add(new VisibilityGrant(
                    grant.id(),
                    grant.resourceType(),
                    grant.resourceId(),
                    grant.targetType(),
                    grant.targetId(),
                    grant.includeSubdepartments(),
                    grant.createdAt(),
                    label,
                    sublabel));
        }
        return enriched;
    }

    /**
     * 按关键词检索当前管理员可授权的活跃用户列表（超级管理员可搜全员，部门管理员限于管辖部门内）。
     */
    @SuppressWarnings("null")
    public List<GrantableUserDto> searchGrantableUsers(String actorUserId, String query, int limit) {
        UserAccessSnapshot snapshot = getUserSnapshot(actorUserId);
        if (snapshot == null || !snapshot.isActive()
                || (snapshot.role() != UserRole.SUPER_ADMIN && snapshot.role() != UserRole.DEPT_ADMIN)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        Set<String> allowedUserIds = resolveDeptAdminAllowedUserIds(snapshot);
        if (allowedUserIds != null && allowedUserIds.isEmpty()) {
            return List.of();
        }
        int safeLimit = Math.min(50, Math.max(1, limit));
        LambdaQueryWrapper<UserEntity> qw = new LambdaQueryWrapper<UserEntity>()
                .isNull(UserEntity::getDeletedAt)
                .eq(UserEntity::getStatus, UserStatus.ACTIVE);
        if (allowedUserIds != null) {
            qw.in(UserEntity::getId, allowedUserIds);
        }
        String keyword = query != null ? query.trim() : "";
        if (!keyword.isEmpty()) {
            qw.and(w -> w.like(UserEntity::getDisplayName, keyword)
                    .or()
                    .like(UserEntity::getEmail, keyword)
                    .or()
                    .like(UserEntity::getEmployeeNo, keyword)
                    .or()
                    .like(UserEntity::getId, keyword));
        }
        qw.orderByAsc(UserEntity::getDisplayName)
                .orderByAsc(UserEntity::getId)
                .last("LIMIT " + safeLimit);
        List<UserEntity> users = userMapper.selectList(qw);
        return users.isEmpty() ? List.of() : toGrantableUserDtos(users);
    }

    @SuppressWarnings("null")
    private Set<String> resolveDeptAdminAllowedUserIds(UserAccessSnapshot snapshot) {
        if (snapshot.role() != UserRole.DEPT_ADMIN) {
            return null;
        }
        Set<String> activeManagedDeptIds = listActiveDepartmentIds(snapshot.managedDepartmentIds());
        if (activeManagedDeptIds.isEmpty()) {
            return Set.of();
        }
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getDepartmentId, activeManagedDeptIds));
        Set<String> userIds = new LinkedHashSet<>(memberships.size());
        for (UserDepartmentEntity membership : memberships) {
            userIds.add(membership.getUserId());
        }
        return userIds;
    }

    @SuppressWarnings("null")
    private List<GrantableUserDto> toGrantableUserDtos(List<UserEntity> users) {
        List<String> matchedUserIds = users.stream().map(UserEntity::getId).toList();
        List<UserDepartmentEntity> userDepts = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getUserId, matchedUserIds));
        Set<String> deptIds = new LinkedHashSet<>();
        for (UserDepartmentEntity ud : userDepts) {
            deptIds.add(ud.getDepartmentId());
        }
        Map<String, String> deptNameById = new HashMap<>();
        for (DepartmentEntity dept : listActiveDepartments(deptIds)) {
            deptNameById.put(dept.getId(), dept.getName());
        }
        Map<String, List<String>> deptNamesByUserId = new HashMap<>();
        for (UserDepartmentEntity ud : userDepts) {
            String name = deptNameById.get(ud.getDepartmentId());
            if (name != null) {
                deptNamesByUserId.computeIfAbsent(ud.getUserId(), k -> new ArrayList<>()).add(name);
            }
        }
        List<GrantableUserDto> result = new ArrayList<>(users.size());
        for (UserEntity user : users) {
            result.add(new GrantableUserDto(
                    user.getId(),
                    user.getDisplayName(),
                    user.getEmail(),
                    user.getEmployeeNo(),
                    deptNamesByUserId.getOrDefault(user.getId(), List.of())));
        }
        return result;
    }

    public record GrantableUserDto(
            String id,
            String displayName,
            String email,
            String employeeNo,
            List<String> departmentNames) {
    }

    private static VisibilityGrant toModel(ResourceVisibilityGrantEntity entity) {
        return new VisibilityGrant(
                entity.getId(),
                entity.getResourceType(),
                entity.getResourceId(),
                entity.getTargetType(),
                entity.getTargetId(),
                Boolean.TRUE.equals(entity.getIncludeSubdepartments()),
                entity.getCreatedAt());
    }

    @SuppressWarnings("null")
    private void ensureUsersActiveAndAuthorized(
            UserAccessSnapshot snapshot, List<String> userIdsToCheck) {
        if (userIdsToCheck.isEmpty()) {
            return;
        }
        List<UserEntity> users = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .in(UserEntity::getId, userIdsToCheck)
                        .isNull(UserEntity::getDeletedAt)
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE));
        Set<String> activeUserIds = new HashSet<>(users.size());
        for (UserEntity user : users) {
            activeUserIds.add(user.getId());
        }
        for (String userId : userIdsToCheck) {
            if (!activeUserIds.contains(userId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_user_not_found");
            }
        }
        if (snapshot.role() == UserRole.SUPER_ADMIN) {
            return;
        }
        Set<String> managedDeptIds = snapshot.managedDepartmentIds();
        if (managedDeptIds.isEmpty()) {
            throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
        }
        Set<String> activeManagedDeptIds = listActiveDepartmentIds(managedDeptIds);
        if (activeManagedDeptIds.isEmpty()) {
            throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
        }
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getUserId, userIdsToCheck)
                        .in(UserDepartmentEntity::getDepartmentId, activeManagedDeptIds));
        Set<String> usersInManagedDepts = new HashSet<>(memberships.size());
        for (UserDepartmentEntity membership : memberships) {
            usersInManagedDepts.add(membership.getUserId());
        }
        for (String userId : userIdsToCheck) {
            if (!usersInManagedDepts.contains(userId)) {
                throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
            }
        }
    }

    private record ValidatedExplicitGrants(
            List<VisibilityGrantInput> normalized,
            List<String> departmentIdsToVerify,
            List<String> userIdsToVerify) {
    }

    private record DepartmentMembership(Set<String> directIds, Set<String> ancestorIds) {
        static final DepartmentMembership EMPTY = new DepartmentMembership(Set.of(), Set.of());
    }

    private record ManagedDepartmentScope(Set<String> managedIds, Set<String> subtreeManagedIds) {
        static final ManagedDepartmentScope EMPTY = new ManagedDepartmentScope(Set.of(), Set.of());
    }

    public record SnapshotCacheStats(long hits, long misses, long evictions, int size) {
        public double hitRate() {
            long total = hits + misses;
            return total == 0L ? 0.0 : (double) hits / total;
        }
    }

    static final class SnapshotCache {
        private record CachedSnapshot(UserAccessSnapshot snapshot) {
        }

        private final Cache<String, CachedSnapshot> cache;
        private final long snapshotTtlNanos;
        private final long jitterNanos;
        private final long missTtlNanos;
        private final AtomicLong invalidationCount = new AtomicLong();

        SnapshotCache(Clock clock, long baseTtlMillis, long jitterMillis, int maxEntries) {
            this(
                    clock,
                    baseTtlMillis,
                    jitterMillis,
                    maxEntries,
                    DEFAULT_SNAPSHOT_CACHE_MISS_TTL.toMillis());
        }

        SnapshotCache(
                Clock clock,
                long baseTtlMillis,
                long jitterMillis,
                int maxEntries,
                long missTtlMillis) {
            Objects.requireNonNull(clock, "clock");
            this.snapshotTtlNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, baseTtlMillis));
            this.jitterNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, jitterMillis));
            this.missTtlNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, missTtlMillis));
            this.cache = Caffeine.newBuilder()
                    .maximumSize(Math.max(1, maxEntries))
                    .recordStats()
                    .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
                    .expireAfter(new SnapshotExpiry())
                    .build();
        }

        UserAccessSnapshot get(String userId, Function<String, UserAccessSnapshot> loader) {
            CachedSnapshot cached = cache.get(userId, id -> new CachedSnapshot(loader.apply(id)));
            return cached.snapshot();
        }

        void evict(String userId) {
            if (cache.asMap().remove(userId) != null) {
                invalidationCount.incrementAndGet();
            }
        }

        void clear() {
            cache.cleanUp();
            long removed = cache.estimatedSize();
            cache.invalidateAll();
            cache.cleanUp();
            if (removed > 0L) {
                invalidationCount.addAndGet(removed);
            }
        }

        int size() {
            cache.cleanUp();
            return (int) cache.estimatedSize();
        }

        SnapshotCacheStats stats() {
            cache.cleanUp();
            CacheStats stats = cache.stats();
            return new SnapshotCacheStats(
                    stats.hitCount(),
                    stats.missCount(),
                    stats.evictionCount() + invalidationCount.get(),
                    (int) cache.estimatedSize());
        }

        private final class SnapshotExpiry implements Expiry<String, CachedSnapshot> {
            @Override
            public long expireAfterCreate(String key, CachedSnapshot value, long currentTime) {
                if (value.snapshot() == null) {
                    return missTtlNanos;
                }
                long jitter = jitterNanos > 0L
                        ? ThreadLocalRandom.current().nextLong(jitterNanos + 1L)
                        : 0L;
                return snapshotTtlNanos + jitter;
            }

            @Override
            public long expireAfterUpdate(
                    String key, CachedSnapshot value, long currentTime, long currentDuration) {
                return expireAfterCreate(key, value, currentTime);
            }

            @Override
            public long expireAfterRead(
                    String key, CachedSnapshot value, long currentTime, long currentDuration) {
                return currentDuration;
            }
        }
    }
}
