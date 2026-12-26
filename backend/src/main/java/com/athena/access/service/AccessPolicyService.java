package com.athena.access.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.UserAccessSnapshotStore.SnapshotCache;
import com.athena.access.service.UserAccessSnapshotStore.SnapshotCacheStats;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.service.UserLookupService;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 统一三层权限引擎门面服务：编排快照缓存、规则判定与可见性授权。
 */
@Service
public class AccessPolicyService {

    public static final String SNAPSHOT_EVICT_CHANNEL = UserAccessSnapshotStore.SNAPSHOT_EVICT_CHANNEL;
    public static final String EVICT_ALL_TOKEN = UserAccessSnapshotStore.EVICT_ALL_TOKEN;

    static final Duration DEFAULT_SNAPSHOT_CACHE_TTL = UserAccessSnapshotStore.DEFAULT_SNAPSHOT_CACHE_TTL;
    static final long DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS =
            UserAccessSnapshotStore.DEFAULT_SNAPSHOT_CACHE_JITTER_MILLIS;
    static final int DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES =
            UserAccessSnapshotStore.DEFAULT_SNAPSHOT_CACHE_MAX_ENTRIES;
    static final Duration DEFAULT_SNAPSHOT_CACHE_MISS_TTL =
            UserAccessSnapshotStore.DEFAULT_SNAPSHOT_CACHE_MISS_TTL;

    private final UserAccessSnapshotStore snapshotStore;
    private final VisibilityGrantService grantService;

    @Autowired
    public AccessPolicyService(
            UserAccessSnapshotStore snapshotStore,
            VisibilityGrantService grantService) {
        this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
        this.grantService = Objects.requireNonNull(grantService, "grantService");
    }

    public AccessPolicyService(
            UserLookupService userLookupService,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock) {
        this(
                userLookupService,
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

    public AccessPolicyService(
            UserLookupService userLookupService,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(
                new UserAccessSnapshotStore(
                        userLookupService,
                        departmentMapper,
                        userDepartmentMapper,
                        deptAdminScopeMapper,
                        clock,
                        redisTemplateProvider),
                new VisibilityGrantService(
                        userLookupService,
                        departmentMapper,
                        userDepartmentMapper,
                        grantMapper,
                        clock));
    }

    AccessPolicyService(
            UserLookupService userLookupService,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock,
            SnapshotCache snapshotCache,
            BiConsumer<String, String> evictionPublisher) {
        this(
                new UserAccessSnapshotStore(
                        userLookupService,
                        departmentMapper,
                        userDepartmentMapper,
                        deptAdminScopeMapper,
                        snapshotCache,
                        evictionPublisher),
                new VisibilityGrantService(
                        userLookupService,
                        departmentMapper,
                        userDepartmentMapper,
                        grantMapper,
                        clock));
    }

    public UserAccessSnapshot getUserSnapshot(String userId) {
        return snapshotStore.getUserSnapshot(userId);
    }

    public ReadableResourceCriteria readableResourceCriteria(String userId) {
        return ReadableResourceCriteria.fromSnapshot(snapshotStore.getUserSnapshot(userId));
    }

    public void evictUserSnapshot(String userId) {
        snapshotStore.evictUserSnapshot(userId);
    }

    public void evictLocalUserSnapshot(String userId) {
        snapshotStore.evictLocalUserSnapshot(userId);
    }

    public void evictAllUserSnapshots() {
        snapshotStore.evictAllUserSnapshots();
    }

    public SnapshotCacheStats getSnapshotCacheStats() {
        return snapshotStore.getSnapshotCacheStats();
    }

    public void evictLocalAllUserSnapshots() {
        snapshotStore.evictLocalAllUserSnapshots();
    }

    public void evictUserSnapshotAfterCommit(String userId) {
        snapshotStore.evictUserSnapshotAfterCommit(userId);
    }

    public void evictAllUserSnapshotsAfterCommit() {
        snapshotStore.evictAllUserSnapshotsAfterCommit();
    }

    public boolean canReadTarget(String userId, ResourceAccessTarget target) {
        return canReadTarget(getUserSnapshot(userId), target);
    }

    public boolean canReadTarget(UserAccessSnapshot snapshot, ResourceAccessTarget target) {
        if (snapshot == null || !snapshot.isActive() || target == null) {
            return false;
        }
        if (target.visibilityScope() != VisibilityScope.DEPARTMENT
                && target.visibilityScope() != VisibilityScope.RESTRICTED) {
            return AccessPolicyEvaluator.evaluateCanRead(snapshot, target, List.of(), Set.of());
        }
        if (target.visibilityScope() == VisibilityScope.DEPARTMENT
                && snapshot.role() == UserRole.SUPER_ADMIN) {
            return AccessPolicyEvaluator.evaluateCanRead(snapshot, target, List.of(), Set.of());
        }
        List<VisibilityGrant> grants = grantService.listGrants(target.resourceType(), target.resourceId());
        Set<String> activeDeptIds = grantService.loadActiveGrantDepartmentIds(grants);
        return AccessPolicyEvaluator.evaluateCanRead(snapshot, target, grants, activeDeptIds);
    }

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
                : grantService.listGrantsForResources(resourceType, grantResourceIds);
        List<VisibilityGrant> allGrants = new ArrayList<>();
        for (List<VisibilityGrant> list : grantsMap.values()) {
            allGrants.addAll(list);
        }
        Set<String> activeDeptIds = grantService.loadActiveGrantDepartmentIds(allGrants);

        List<ResourceAccessTarget> readable = new ArrayList<>();
        for (ResourceAccessTarget target : candidates) {
            List<VisibilityGrant> grants = grantsMap.getOrDefault(target.resourceId(), List.of());
            if (AccessPolicyEvaluator.evaluateCanRead(snapshot, target, grants, activeDeptIds)) {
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
        return AccessPolicyEvaluator.evaluateCanManage(
                getUserSnapshot(userId), resourceType, visibilityScope, userId, ownerDepartmentId);
    }

    public boolean canManageResource(String userId, ResourceAccessTarget target) {
        if (target == null) {
            return false;
        }
        return AccessPolicyEvaluator.evaluateCanManage(
                getUserSnapshot(userId),
                target.resourceType(),
                target.visibilityScope(),
                target.ownerId(),
                target.ownerDepartmentId());
    }

    public void requireReadableOrNotFound(
            String userId,
            ResourceAccessTarget target,
            String notFoundCode) {
        if (target == null || !canReadTarget(userId, target)) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
    }

    public void requireManageable(
            String userId,
            ResourceAccessTarget target,
            String notFoundCode) {
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        if (AccessPolicyEvaluator.evaluateCanManage(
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

    public ResolvedVisibilityConfig resolveAndValidateVisibility(
            String userId,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantInput> visibilityGrants,
            boolean forCreate,
            ResourceAccessTarget existingTarget,
            boolean preserveExistingGrantsWhenNone) {
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return grantService.resolveAndValidateVisibility(
                snapshot,
                userId,
                resourceType,
                visibilityScope,
                ownerDepartmentId,
                visibilityGrants,
                forCreate,
                existingTarget,
                preserveExistingGrantsWhenNone);
    }

    public List<VisibilityGrant> replaceResourceGrants(
            ResourceType resourceType,
            String resourceId,
            List<VisibilityGrantInput> grants) {
        return grantService.replaceResourceGrants(resourceType, resourceId, grants);
    }

    public void deleteResourceGrants(ResourceType resourceType, String resourceId) {
        grantService.deleteResourceGrants(resourceType, resourceId);
    }

    public List<VisibilityGrant> listGrants(ResourceType resourceType, String resourceId) {
        return grantService.listGrants(resourceType, resourceId);
    }

    public Map<String, List<VisibilityGrant>> listGrantsForResources(
            ResourceType resourceType,
            Collection<String> resourceIds) {
        return grantService.listGrantsForResources(resourceType, resourceIds);
    }

    public List<GrantableUserDto> searchGrantableUsers(String actorUserId, String query, int limit) {
        return grantService.searchGrantableUsers(getUserSnapshot(actorUserId), query, limit);
    }

    public static List<String> parseDepartmentPathIds(String path) {
        return AccessPolicyEvaluator.parseDepartmentPathIds(path);
    }

    public static boolean evaluateCanRead(
            UserAccessSnapshot snapshot,
            ResourceAccessTarget target,
            List<VisibilityGrant> grants,
            Set<String> activeGrantDepartmentIds) {
        return AccessPolicyEvaluator.evaluateCanRead(
                snapshot, target, grants, activeGrantDepartmentIds);
    }

    public static boolean evaluateCanManage(
            UserAccessSnapshot snapshot,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerId,
            String ownerDepartmentId) {
        return AccessPolicyEvaluator.evaluateCanManage(
                snapshot, resourceType, visibilityScope, ownerId, ownerDepartmentId);
    }

    static List<String> pruneRedundantPrefixes(List<String> prefixes) {
        return AccessPolicyEvaluator.pruneRedundantPrefixes(prefixes);
    }

    static String escapeLikePrefix(String prefix) {
        return AccessPolicyEvaluator.escapeLikePrefix(prefix);
    }

    public record GrantableUserDto(
            String id,
            String displayName,
            String email,
            String employeeNo,
            List<String> departmentNames) {
    }
}
