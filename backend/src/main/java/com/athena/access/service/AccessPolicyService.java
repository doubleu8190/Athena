package com.athena.access.service;

import com.athena.access.entity.ResourceVisibilityGrantEntity;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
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
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 统一三层权限引擎应用服务：实时鉴权、可读资源过滤与可见性配置校验。
 */
@Service
public class AccessPolicyService {

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final ResourceVisibilityGrantMapper grantMapper;
    private final Clock clock;

    public AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.grantMapper = grantMapper;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 实时读取用户的角色、启用状态、活跃祖先部门与管辖子树。
     */
    @SuppressWarnings("null")
    public UserAccessSnapshot getUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, userId.trim())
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
                || snapshot.role() == UserRole.SUPER_ADMIN) {
            return AccessPolicyEvaluator.evaluateCanRead(snapshot, target, List.of(), Set.of());
        }
        List<VisibilityGrant> grants = listGrants(target.resourceType(), target.resourceId());
        Set<String> activeDeptIds = loadActiveGrantDepartmentIds(grants);
        return AccessPolicyEvaluator.evaluateCanRead(snapshot, target, grants, activeDeptIds);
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
        List<String> deptResourceIds = new ArrayList<>();
        for (ResourceAccessTarget target : candidates) {
            if (target.visibilityScope() == VisibilityScope.DEPARTMENT) {
                deptResourceIds.add(target.resourceId());
            }
        }
        Map<String, List<VisibilityGrant>> grantsMap = deptResourceIds.isEmpty()
                ? Map.of()
                : listGrantsForResources(resourceType, deptResourceIds);
        List<VisibilityGrant> allGrants = new ArrayList<>();
        for (List<VisibilityGrant> list : grantsMap.values()) {
            allGrants.addAll(list);
        }
        Set<String> activeDeptIds = loadActiveGrantDepartmentIds(allGrants);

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
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return AccessPolicyEvaluator.evaluateCanManage(
                snapshot, resourceType, visibilityScope, userId, ownerDepartmentId);
    }

    public boolean canManageResource(String userId, ResourceAccessTarget target) {
        if (target == null) {
            return false;
        }
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        return AccessPolicyEvaluator.evaluateCanManage(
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
        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        if (target == null || !canReadTarget(snapshot, target)) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        if (!AccessPolicyEvaluator.evaluateCanManage(
                snapshot,
                target.resourceType(),
                target.visibilityScope(),
                target.ownerId(),
                target.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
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
        VisibilityConfigValidator.validateScopePreconditions(
                resourceType, visibilityScope, normalizedDept, visibilityGrants);

        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        VisibilityConfigValidator.requireManagePermission(
                snapshot, resourceType, visibilityScope, userId, normalizedDept, forCreate, existingTarget);

        if (visibilityScope != VisibilityScope.DEPARTMENT) {
            return new ResolvedVisibilityConfig(visibilityScope, null, List.of());
        }
        if (!listActiveDepartmentIds(List.of(normalizedDept)).contains(normalizedDept)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_found");
        }
        if (visibilityGrants == null) {
            return VisibilityConfigValidator.resolveDefaultDepartmentGrants(
                    snapshot, normalizedDept, forCreate, existingTarget, preserveExistingGrantsWhenNone);
        }
        VisibilityConfigValidator.ValidatedExplicitGrants validated = VisibilityConfigValidator
                .validateExplicitGrants(snapshot, visibilityGrants);
        ensureAllDepartmentsActive(validated.departmentIdsToVerify());
        return new ResolvedVisibilityConfig(
                visibilityScope, normalizedDept, validated.normalized());
    }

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
            grantMapper.insert(entity);
            saved.add(toModel(entity));
        }
        return saved;
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public void deleteResourceGrants(ResourceType resourceType, String resourceId) {
        grantMapper.delete(
                new LambdaQueryWrapper<ResourceVisibilityGrantEntity>()
                        .eq(ResourceVisibilityGrantEntity::getResourceType, resourceType)
                        .eq(ResourceVisibilityGrantEntity::getResourceId, resourceId));
    }

    @SuppressWarnings("null")
    public List<VisibilityGrant> listGrants(ResourceType resourceType, String resourceId) {
        List<ResourceVisibilityGrantEntity> rows = grantMapper.selectList(
                new LambdaQueryWrapper<ResourceVisibilityGrantEntity>()
                        .eq(ResourceVisibilityGrantEntity::getResourceType, resourceType)
                        .eq(ResourceVisibilityGrantEntity::getResourceId, resourceId));
        return rows.stream().map(AccessPolicyService::toModel).toList();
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
        Map<String, List<VisibilityGrant>> result = new LinkedHashMap<>();
        for (ResourceVisibilityGrantEntity row : rows) {
            result.computeIfAbsent(row.getResourceId(), k -> new ArrayList<>()).add(toModel(row));
        }
        return result;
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

        List<DepartmentEntity> activeMemberDepts = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, memberDeptIds)
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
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
        List<DepartmentEntity> activeScopedDepts = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, scopeFlags.keySet())
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));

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
        if (subtreePaths.isEmpty()) {
            return;
        }
        List<DepartmentEntity> allActive = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
        for (DepartmentEntity dept : allActive) {
            if (matchesAnyPrefix(dept.getPath(), subtreePaths)) {
                managedIds.add(dept.getId());
                subtreeManagedIds.add(dept.getId());
            }
        }
    }

    private static boolean matchesAnyPrefix(String path, List<String> prefixes) {
        if (path == null) {
            return false;
        }
        for (String prefix : prefixes) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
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
    private Set<String> listActiveDepartmentIds(Collection<String> deptIds) {
        if (deptIds == null || deptIds.isEmpty()) {
            return Set.of();
        }
        List<DepartmentEntity> rows = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, deptIds)
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
        Set<String> active = new HashSet<>();
        for (DepartmentEntity row : rows) {
            active.add(row.getId());
        }
        return active;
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

    private record DepartmentMembership(Set<String> directIds, Set<String> ancestorIds) {
        static final DepartmentMembership EMPTY = new DepartmentMembership(Set.of(), Set.of());
    }

    private record ManagedDepartmentScope(Set<String> managedIds, Set<String> subtreeManagedIds) {
        static final ManagedDepartmentScope EMPTY = new ManagedDepartmentScope(Set.of(), Set.of());
    }
}
