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
import com.athena.access.service.AccessPolicyService.GrantableUserDto;
import com.athena.common.Ids;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class VisibilityGrantService {

    private static final int GRANT_WRITE_BATCH_SIZE = 200;

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final ResourceVisibilityGrantMapper grantMapper;
    private final Clock clock;

    public VisibilityGrantService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            ResourceVisibilityGrantMapper grantMapper,
            Clock clock) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.grantMapper = grantMapper;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public ResolvedVisibilityConfig resolveAndValidateVisibility(
            UserAccessSnapshot snapshot,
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
        List<VisibilityGrant> models = enrichGrantUserLabels(rows.stream().map(VisibilityGrantService::toModel).toList());
        Map<String, List<VisibilityGrant>> result = new LinkedHashMap<>();
        for (VisibilityGrant grant : models) {
            result.computeIfAbsent(grant.resourceId(), k -> new ArrayList<>()).add(grant);
        }
        return result;
    }

    Set<String> loadActiveGrantDepartmentIds(List<VisibilityGrant> grants) {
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
    public List<GrantableUserDto> searchGrantableUsers(
            UserAccessSnapshot snapshot, String query, int limit) {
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
                && !AccessPolicyEvaluator.evaluateCanManage(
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
        if (!AccessPolicyEvaluator.evaluateCanManage(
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

    private record ValidatedExplicitGrants(
            List<VisibilityGrantInput> normalized,
            List<String> departmentIdsToVerify,
            List<String> userIdsToVerify) {
    }
}
