package com.athena.org.service;

import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.DepartmentResponse;
import com.athena.org.model.OrgModels.DeptAdminScopeResponse;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.UserDepartmentItem;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 组织树与企业用户分页查询、人数统计及成员关系装配协作者。
 */
final class OrgQuerySupport {

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;

    record OrgRelations(
            Map<String, List<UserDepartmentItem>> departments,
            Map<String, List<DeptAdminScopeResponse>> scopes) {
    }

    OrgQuerySupport(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
    }

    @SuppressWarnings("null")
    DepartmentListResponse listDepartments(boolean includeArchived) {
        LambdaQueryWrapper<DepartmentEntity> query = new LambdaQueryWrapper<DepartmentEntity>()
                .orderByAsc(DepartmentEntity::getPath)
                .orderByAsc(DepartmentEntity::getSortOrder)
                .orderByAsc(DepartmentEntity::getId);
        if (!includeArchived) {
            query.eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE);
        }
        List<DepartmentEntity> rows = departmentMapper.selectList(query);
        Map<String, Long> userCountMap = loadDepartmentActiveUserCounts();

        List<DepartmentResponse> items = rows.stream()
                .map(
                        row -> new DepartmentResponse(
                                row.getId(),
                                row.getExternalId(),
                                row.getParentId(),
                                row.getName(),
                                row.getPath(),
                                row.getSortOrder() != null ? row.getSortOrder() : 0,
                                row.getStatus(),
                                userCountMap.getOrDefault(row.getId(), 0L),
                                row.getLastSyncedAt(),
                                row.getCreatedAt(),
                                row.getUpdatedAt()))
                .toList();
        return new DepartmentListResponse(items);
    }

    @SuppressWarnings("null")
    OrgUserListResponse listUsers(
            String departmentId,
            boolean includeSubdepartments,
            String roleFilter,
            String statusFilter,
            String query,
            int page,
            int pageSize) {
        String cleanedDept = (departmentId != null && !departmentId.isBlank()) ? departmentId.trim() : null;
        Set<String> filteredUserIds = null;
        if (cleanedDept != null) {
            filteredUserIds = resolveDepartmentUserIds(cleanedDept, includeSubdepartments);
            if (filteredUserIds.isEmpty()) {
                return new OrgUserListResponse(List.of(), 0L, page, pageSize);
            }
        }

        LambdaQueryWrapper<UserEntity> userQuery = buildUserFilterQuery(filteredUserIds, roleFilter, statusFilter,
                query);

        Long totalRaw = userMapper.selectCount(userQuery);
        long total = totalRaw != null ? totalRaw : 0L;
        if (total == 0L) {
            return new OrgUserListResponse(List.of(), 0L, page, pageSize);
        }

        int offset = Math.max(0, (page - 1) * pageSize);
        userQuery
                .orderByAsc(UserEntity::getCreatedAt)
                .orderByAsc(UserEntity::getId)
                .last("LIMIT " + pageSize + " OFFSET " + offset);
        List<UserEntity> pageRows = userMapper.selectList(userQuery);
        List<String> userIds = pageRows.stream().map(UserEntity::getId).toList();
        OrgRelations relations = loadOrgRelations(userIds);

        List<OrgUserResponse> items = pageRows.stream().map(row -> buildOrgUserResponse(row, relations)).toList();
        return new OrgUserListResponse(items, total, page, pageSize);
    }

    @SuppressWarnings("null")
    UserOrgMembership getUserOrgMembership(String userId) {
        OrgRelations relations = loadOrgRelations(List.of(userId));
        List<UserDepartmentItem> depts = relations.departments().getOrDefault(userId, List.of());
        List<String> managedIds = relations.scopes().getOrDefault(userId, List.of()).stream()
                .map(DeptAdminScopeResponse::departmentId)
                .toList();
        return new UserOrgMembership(depts, managedIds);
    }

    @SuppressWarnings("null")
    List<OrgUserResponse> listActiveMockUsers() {
        List<UserEntity> rows = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getAuthProvider, "mock")
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                        .isNull(UserEntity::getDeletedAt)
                        .orderByAsc(UserEntity::getEmployeeNo)
                        .orderByAsc(UserEntity::getId));
        List<String> userIds = rows.stream().map(UserEntity::getId).toList();
        OrgRelations relations = loadOrgRelations(userIds);
        return rows.stream().map(row -> buildOrgUserResponse(row, relations)).toList();
    }

    OrgUserResponse buildSingleUserResponse(UserEntity row) {
        OrgRelations relations = loadOrgRelations(List.of(row.getId()));
        return buildOrgUserResponse(row, relations);
    }

    @SuppressWarnings("null")
    private Set<String> resolveDepartmentUserIds(
            String departmentId, boolean includeSubdepartments) {
        DepartmentEntity targetDept = departmentMapper.selectById(departmentId);
        if (targetDept == null) {
            return Set.of();
        }
        List<String> matchedDeptIds = includeSubdepartments
                ? loadSubtreeDepartmentIds(targetDept)
                : List.of(targetDept.getId());
        if (matchedDeptIds.isEmpty()) {
            return Set.of();
        }
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getDepartmentId, matchedDeptIds));
        Set<String> userIds = new LinkedHashSet<>();
        for (UserDepartmentEntity m : memberships) {
            userIds.add(m.getUserId());
        }
        return userIds;
    }

    @SuppressWarnings("null")
    private List<String> loadSubtreeDepartmentIds(DepartmentEntity targetDept) {
        LambdaQueryWrapper<DepartmentEntity> deptQuery = new LambdaQueryWrapper<DepartmentEntity>()
                .likeRight(DepartmentEntity::getPath, targetDept.getPath());
        if (targetDept.getStatus() == DepartmentStatus.ACTIVE) {
            deptQuery.eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE);
        }
        return departmentMapper.selectList(deptQuery).stream()
                .map(DepartmentEntity::getId)
                .toList();
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserEntity> buildUserFilterQuery(
            Set<String> filteredUserIds,
            String roleFilter,
            String statusFilter,
            String query) {
        LambdaQueryWrapper<UserEntity> userQuery = new LambdaQueryWrapper<UserEntity>()
                .isNull(UserEntity::getDeletedAt);
        if (filteredUserIds != null) {
            userQuery.in(UserEntity::getId, filteredUserIds);
        }
        if (roleFilter != null && !roleFilter.isBlank()) {
            userQuery.eq(UserEntity::getRole, parseRoleOrThrow(roleFilter));
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            userQuery.eq(UserEntity::getStatus, parseStatusOrThrow(statusFilter));
        }
        if (query != null && !query.isBlank()) {
            String q = query.trim();
            userQuery.and(
                    w -> w.like(UserEntity::getDisplayName, q)
                            .or()
                            .like(UserEntity::getEmail, q)
                            .or()
                            .like(UserEntity::getEmployeeNo, q));
        }
        return userQuery;
    }

    @SuppressWarnings("null")
    private Map<String, Long> loadDepartmentActiveUserCounts() {
        List<UserEntity> activeUsers = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                        .isNull(UserEntity::getDeletedAt));
        if (activeUsers.isEmpty()) {
            return Map.of();
        }
        Set<String> activeUserIds = new HashSet<>(activeUsers.size());
        for (UserEntity u : activeUsers) {
            activeUserIds.add(u.getId());
        }
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(null);
        Map<String, Long> counts = new HashMap<>();
        for (UserDepartmentEntity m : memberships) {
            if (activeUserIds.contains(m.getUserId())) {
                counts.merge(m.getDepartmentId(), 1L, Long::sum);
            }
        }
        return counts;
    }

    @SuppressWarnings("null")
    private OrgRelations loadOrgRelations(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return new OrgRelations(Map.of(), Map.of());
        }
        List<DepartmentEntity> activeDepts = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE)
                        .orderByAsc(DepartmentEntity::getPath)
                        .orderByAsc(DepartmentEntity::getSortOrder)
                        .orderByAsc(DepartmentEntity::getId));
        Map<String, DepartmentEntity> deptMap = new LinkedHashMap<>();
        for (DepartmentEntity d : activeDepts) {
            deptMap.put(d.getId(), d);
        }

        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getUserId, userIds)
                        .orderByDesc(UserDepartmentEntity::getPrimaryDepartment));
        Map<String, List<UserDepartmentItem>> deptGrouped = new HashMap<>();
        for (UserDepartmentEntity m : memberships) {
            DepartmentEntity dept = deptMap.get(m.getDepartmentId());
            if (dept != null) {
                deptGrouped
                        .computeIfAbsent(m.getUserId(), k -> new ArrayList<>())
                        .add(
                                new UserDepartmentItem(
                                        dept.getId(),
                                        dept.getName(),
                                        dept.getPath(),
                                        Boolean.TRUE.equals(m.getPrimaryDepartment())));
            }
        }

        List<DeptAdminScopeEntity> scopeEntities = deptAdminScopeMapper.selectList(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .in(DeptAdminScopeEntity::getUserId, userIds));
        Map<String, List<DeptAdminScopeResponse>> scopeGrouped = new HashMap<>();
        for (DeptAdminScopeEntity s : scopeEntities) {
            DepartmentEntity dept = deptMap.get(s.getDepartmentId());
            if (dept != null) {
                scopeGrouped
                        .computeIfAbsent(s.getUserId(), k -> new ArrayList<>())
                        .add(
                                new DeptAdminScopeResponse(
                                        dept.getId(),
                                        dept.getName(),
                                        dept.getPath(),
                                        Boolean.TRUE.equals(s.getIncludeSubdepartments())));
            }
        }
        return new OrgRelations(deptGrouped, scopeGrouped);
    }

    @SuppressWarnings("null")
    private static OrgUserResponse buildOrgUserResponse(UserEntity row, OrgRelations relations) {
        List<UserDepartmentItem> depts = relations.departments().getOrDefault(row.getId(), List.of());
        List<DeptAdminScopeResponse> scopes = relations.scopes().getOrDefault(row.getId(), List.of());
        List<String> managedIds = scopes.stream().map(DeptAdminScopeResponse::departmentId).toList();
        return new OrgUserResponse(
                row.getId(),
                row.getEmail(),
                row.getDisplayName(),
                row.getRole(),
                row.getStatus(),
                row.getAuthProvider(),
                row.getEmployeeNo(),
                row.getJobTitle(),
                row.getAvatarUrl(),
                row.getLastSyncedAt(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                depts,
                scopes,
                managedIds);
    }

    private static UserRole parseRoleOrThrow(String raw) {
        try {
            return UserRole.fromValue(raw != null ? raw.trim() : null);
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_role_invalid");
        }
    }

    private static UserStatus parseStatusOrThrow(String raw) {
        try {
            return UserStatus.fromValue(raw != null ? raw.trim() : null);
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_status_invalid");
        }
    }
}
