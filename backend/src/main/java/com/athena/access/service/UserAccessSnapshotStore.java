package com.athena.access.service;

import com.athena.access.model.AccessModels.UserAccessSnapshot;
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
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class UserAccessSnapshotStore {

    public static final String SNAPSHOT_EVICT_CHANNEL = "athena:access:snapshot:evict";
    public static final String EVICT_ALL_TOKEN = "*";

    static final Duration DEFAULT_SNAPSHOT_CACHE_TTL = Duration.ofSeconds(30);
    static final long DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS = 10_000L;
    static final int DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES = 10_000;
    static final Duration DEFAULT_SNAPSHOT_CACHE_MISS_TTL = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(UserAccessSnapshotStore.class);

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final SnapshotCache snapshotCache;
    private final BiConsumer<String, String> evictionPublisher;

    @Autowired
    public UserAccessSnapshotStore(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            Clock clock,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                new SnapshotCache(
                        clock,
                        DEFAULT_SNAPSHOT_CACHE_TTL.toMillis(),
                        DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS,
                        DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES),
                createRedisEvictionPublisher(
                        redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null));
    }

    UserAccessSnapshotStore(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            SnapshotCache snapshotCache,
            BiConsumer<String, String> evictionPublisher) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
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

    public UserAccessSnapshot getUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return snapshotCache.get(userId.trim(), this::loadUserSnapshotFromDb);
    }

    public void evictUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String normalized = userId.trim();
        evictLocalUserSnapshot(normalized);
        publishEviction(normalized);
    }

    public void evictLocalUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        snapshotCache.evict(userId.trim());
    }

    public void evictAllUserSnapshots() {
        evictLocalAllUserSnapshots();
        publishEviction(EVICT_ALL_TOKEN);
    }

    public SnapshotCacheStats getSnapshotCacheStats() {
        return snapshotCache.stats();
    }

    public void evictLocalAllUserSnapshots() {
        snapshotCache.clear();
    }

    public void evictUserSnapshotAfterCommit(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        runAfterCommit(() -> evictUserSnapshot(userId));
    }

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
            candidateAncestors.addAll(AccessPolicyEvaluator.parseDepartmentPathIds(dept.getPath()));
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
        List<String> prefixes = AccessPolicyEvaluator.pruneRedundantPrefixes(subtreePaths);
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
                        wrapper.likeRight(
                                DepartmentEntity::getPath,
                                AccessPolicyEvaluator.escapeLikePrefix(prefixes.get(i)));
                    }
                });
        List<DepartmentEntity> matched = departmentMapper.selectList(query);
        for (DepartmentEntity dept : matched) {
            managedIds.add(dept.getId());
            subtreeManagedIds.add(dept.getId());
        }
    }

    @SuppressWarnings("null")
    List<DepartmentEntity> listActiveDepartments(Collection<String> deptIds) {
        if (deptIds == null || deptIds.isEmpty()) {
            return List.of();
        }
        return departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, deptIds)
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
    }

    Set<String> listActiveDepartmentIds(Collection<String> deptIds) {
        List<DepartmentEntity> rows = listActiveDepartments(deptIds);
        Set<String> active = new HashSet<>(rows.size());
        for (DepartmentEntity row : rows) {
            active.add(row.getId());
        }
        return active;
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
