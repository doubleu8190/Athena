package com.athena.access.service;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.common.Ids;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.access.entity.ResourceVisibilityGrantEntity;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;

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

    public AccessPolicyService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            ResourceVisibilityGrantMapper grantMapper) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.grantMapper = grantMapper;
    }

    /**
     * 实时读取用户的角色、启用状态、活跃祖先部门与管辖子树。
     */
    @SuppressWarnings("null")
    public UserAccessSnapshot getUserSnapshot(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        String normalizedUserId = userId.trim();
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, normalizedUserId)
                        .isNull(UserEntity::getDeletedAt));
        if (user == null) {
            return null;
        }

        UserRole role = user.getRole();
        boolean isActive = user.getStatus() == UserStatus.ACTIVE;
        if (!isActive) {
            return new UserAccessSnapshot(
                    user.getId(), role, false, Set.of(), Set.of(), Set.of(), Set.of());
        }

        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .eq(UserDepartmentEntity::getUserId, user.getId()));
        Set<String> memberDeptIds = new LinkedHashSet<>();
        for (UserDepartmentEntity m : memberships) {
            memberDeptIds.add(m.getDepartmentId());
        }

        Set<String> directIds = new HashSet<>();
        Set<String> candidateAncestors = new HashSet<>();
        if (!memberDeptIds.isEmpty()) {
            List<DepartmentEntity> activeMemberDepts = departmentMapper.selectList(
                    new LambdaQueryWrapper<DepartmentEntity>()
                            .in(DepartmentEntity::getId, memberDeptIds)
                            .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
            for (DepartmentEntity dept : activeMemberDepts) {
                directIds.add(dept.getId());
                candidateAncestors.add(dept.getId());
                candidateAncestors.addAll(AccessPolicyEvaluator.parseDepartmentPathIds(dept.getPath()));
            }
        }

        // 过滤掉路径上已被归档的上级部门，确保归档部门授权不再误匹配
        Set<String> ancestorIds = new HashSet<>(directIds);
        Set<String> extraAncestors = new HashSet<>(candidateAncestors);
        extraAncestors.removeAll(directIds);
        if (!extraAncestors.isEmpty()) {
            List<DepartmentEntity> activeExtra = departmentMapper.selectList(
                    new LambdaQueryWrapper<DepartmentEntity>()
                            .in(DepartmentEntity::getId, extraAncestors)
                            .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
            for (DepartmentEntity dept : activeExtra) {
                ancestorIds.add(dept.getId());
            }
        }

        Set<String> managedIds = new HashSet<>();
        Set<String> subtreeManagedIds = new HashSet<>();
        if (role == UserRole.DEPT_ADMIN) {
            List<DeptAdminScopeEntity> scopes = deptAdminScopeMapper.selectList(
                    new LambdaQueryWrapper<DeptAdminScopeEntity>()
                            .eq(DeptAdminScopeEntity::getUserId, user.getId()));
            if (!scopes.isEmpty()) {
                Map<String, Boolean> scopeFlags = new HashMap<>();
                for (DeptAdminScopeEntity s : scopes) {
                    scopeFlags.put(s.getDepartmentId(), Boolean.TRUE.equals(s.getIncludeSubdepartments()));
                }
                List<DepartmentEntity> activeScopedDepts = departmentMapper.selectList(
                        new LambdaQueryWrapper<DepartmentEntity>()
                                .in(DepartmentEntity::getId, scopeFlags.keySet())
                                .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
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
                if (!subtreePaths.isEmpty()) {
                    List<DepartmentEntity> allActive = departmentMapper.selectList(
                            new LambdaQueryWrapper<DepartmentEntity>()
                                    .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
                    for (DepartmentEntity dept : allActive) {
                        String path = dept.getPath();
                        if (path == null) {
                            continue;
                        }
                        for (String prefix : subtreePaths) {
                            if (path.startsWith(prefix)) {
                                managedIds.add(dept.getId());
                                subtreeManagedIds.add(dept.getId());
                                break;
                            }
                        }
                    }
                }
            }
        }

        return new UserAccessSnapshot(
                user.getId(),
                role,
                true,
                Collections.unmodifiableSet(directIds),
                Collections.unmodifiableSet(ancestorIds),
                Collections.unmodifiableSet(managedIds),
                Collections.unmodifiableSet(subtreeManagedIds));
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
        if (visibilityScope == VisibilityScope.PERSONAL && !resourceType.supportsPersonalScope()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_scope_unsupported");
        }

        String normalizedDept = (ownerDepartmentId != null && !ownerDepartmentId.isBlank())
                ? ownerDepartmentId.trim()
                : null;

        if (visibilityScope == VisibilityScope.DEPARTMENT) {
            if (normalizedDept == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_required");
            }
        } else {
            if (normalizedDept != null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_allowed");
            }
            if (visibilityGrants != null && !visibilityGrants.isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_not_allowed");
            }
        }

        UserAccessSnapshot snapshot = getUserSnapshot(userId);
        if (snapshot == null || !snapshot.isActive()) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }

        if (existingTarget != null
                && !AccessPolicyEvaluator.evaluateCanManage(
                        snapshot,
                        existingTarget.resourceType(),
                        existingTarget.visibilityScope(),
                        existingTarget.ownerId(),
                        existingTarget.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }

        String targetOwnerId = forCreate ? userId : (existingTarget != null ? existingTarget.ownerId() : userId);
        if (!AccessPolicyEvaluator.evaluateCanManage(
                snapshot, resourceType, visibilityScope, targetOwnerId, normalizedDept)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }

        if (visibilityScope != VisibilityScope.DEPARTMENT) {
            return new ResolvedVisibilityConfig(visibilityScope, null, List.of());
        }

        Set<String> activeOwnerDepts = listActiveDepartmentIds(List.of(normalizedDept));
        if (!activeOwnerDepts.contains(normalizedDept)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_found");
        }

        if (visibilityGrants == null) {
            if (!forCreate
                    && preserveExistingGrantsWhenNone
                    && existingTarget != null
                    && existingTarget.visibilityScope() == VisibilityScope.DEPARTMENT
                    && normalizedDept.equals(existingTarget.ownerDepartmentId())) {
                return new ResolvedVisibilityConfig(visibilityScope, normalizedDept, null);
            }
            boolean defaultIncludeSub = snapshot.role() == UserRole.SUPER_ADMIN
                    || snapshot.subtreeManagedDepartmentIds().contains(normalizedDept);
            VisibilityGrantInput defaultGrant = new VisibilityGrantInput(GrantTargetType.DEPARTMENT, normalizedDept,
                    defaultIncludeSub);
            return new ResolvedVisibilityConfig(visibilityScope, normalizedDept, List.of(defaultGrant));
        }

        List<VisibilityGrantInput> validated = validateExplicitGrants(snapshot, visibilityGrants);
        return new ResolvedVisibilityConfig(visibilityScope, normalizedDept, validated);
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
        Instant now = Instant.now();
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

    private List<VisibilityGrantInput> validateExplicitGrants(
            UserAccessSnapshot snapshot,
            List<VisibilityGrantInput> grants) {
        Set<String> seen = new HashSet<>();
        List<VisibilityGrantInput> normalized = new ArrayList<>();
        List<String> deptIdsToCheck = new ArrayList<>();

        for (VisibilityGrantInput grant : grants) {
            if (grant == null || grant.targetType() == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_invalid");
            }
            String targetId = grant.targetId() != null ? grant.targetId().trim() : "";
            if (targetId.isEmpty() || targetId.length() > 64) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_target_invalid");
            }
            String key = grant.targetType().value() + ":" + targetId;
            if (!seen.add(key)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_duplicate");
            }

            if (grant.targetType() == GrantTargetType.ROLE) {
                if (snapshot.role() != UserRole.SUPER_ADMIN) {
                    throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
                }
                try {
                    UserRole.fromValue(targetId);
                } catch (IllegalArgumentException e) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_role_invalid");
                }
                normalized.add(new VisibilityGrantInput(GrantTargetType.ROLE, targetId, false));
            } else if (grant.targetType() == GrantTargetType.DEPARTMENT) {
                if (snapshot.role() != UserRole.SUPER_ADMIN) {
                    if (!snapshot.managedDepartmentIds().contains(targetId)) {
                        throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
                    }
                    if (grant.includeSubdepartments()
                            && !snapshot.subtreeManagedDepartmentIds().contains(targetId)) {
                        throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
                    }
                }
                deptIdsToCheck.add(targetId);
                normalized.add(
                        new VisibilityGrantInput(
                                GrantTargetType.DEPARTMENT,
                                targetId,
                                grant.includeSubdepartments()));
            }
        }

        if (!deptIdsToCheck.isEmpty()) {
            Set<String> activeIds = listActiveDepartmentIds(deptIdsToCheck);
            for (String deptId : deptIdsToCheck) {
                if (!activeIds.contains(deptId)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_department_not_found");
                }
            }
        }
        return normalized;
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
}
