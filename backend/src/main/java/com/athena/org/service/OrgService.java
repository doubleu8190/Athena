package com.athena.org.service;

import com.athena.org.event.UserAccessChangedEvent;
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
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.UserDepartmentItem;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthSessionPort;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 超级管理员专属组织树管理、用户角色分权与启停吊销应用服务。
 */
@Service
public class OrgService {

    private static final int WRITE_BATCH_SIZE = 200;

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final AuthSessionPort authSessionPort;
    private final Clock clock;
    private final ApplicationEventPublisher eventPublisher;

    private record OrgRelations(
            Map<String, List<UserDepartmentItem>> departments,
            Map<String, List<DeptAdminScopeResponse>> scopes) {
    }

    public OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionPort authSessionPort,
            Clock clock) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                authSessionPort,
                clock,
                null);
    }

    @Autowired
    public OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionPort authSessionPort,
            Clock clock,
            ApplicationEventPublisher eventPublisher) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.authSessionPort = authSessionPort;
        this.clock = clock;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 按物化路径与排序索引返回组织部门树列表（含各部门活跃人数）。
     */
    @SuppressWarnings("null")
    public DepartmentListResponse listDepartments(AuthContext actor, boolean includeArchived) {
        requireActiveSuperAdmin(actor);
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
                                row.getCreatedAt(),
                                row.getUpdatedAt()))
                .toList();
        return new DepartmentListResponse(items);
    }

    /**
     * 分页检索企业用户，支持按部门子树、角色、状态与关键词筛选。
     */
    @SuppressWarnings("null")
    public OrgUserListResponse listUsers(
            AuthContext actor,
            String departmentId,
            boolean includeSubdepartments,
            String roleFilter,
            String statusFilter,
            String query,
            int page,
            int pageSize) {
        requireActiveSuperAdmin(actor);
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

    /**
     * 设置用户角色及部门管理范围，在写事务内锁定复核超管与最后一位超管保护。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public OrgUserResponse updateUserRole(
            AuthContext actor,
            String userId,
            UserRole targetRole,
            List<ManagedDepartmentInput> managedDepartments) {
        requireActiveSuperAdmin(actor);

        if (targetRole == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_role_invalid");
        }
        List<ManagedDepartmentInput> effectiveScopes = validateScopeInputs(targetRole, managedDepartments);
        ensureActiveDepartmentsExist(effectiveScopes);

        UserEntity target = userMapper.selectByIdForUpdate(userId);
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_not_found");
        }

        // 防止将系统内最后一位活跃超级管理员降权，导致管理后台锁死
        if (target.getRole() == UserRole.SUPER_ADMIN
                && target.getStatus() == UserStatus.ACTIVE
                && targetRole != UserRole.SUPER_ADMIN) {
            ensureAnotherActiveSuperAdmin();
        }

        Instant now = clock.instant();
        target.setRole(targetRole);
        target.setUpdatedAt(now);
        userMapper.updateById(target);

        replaceDeptAdminScopes(target.getId(), actor.user().id(), effectiveScopes, now);
        evictUserSnapshotAfterCommit(target.getId());
        return buildSingleUserResponse(target);
    }

    /**
     * 启用或停用用户；停用时同事务吊销其全部活跃会话并保护最后一位活跃超管。
     */
    @Transactional(rollbackFor = Exception.class)
    public OrgUserResponse updateUserStatus(
            AuthContext actor, String userId, UserStatus targetStatus) {
        requireActiveSuperAdmin(actor);
        if (targetStatus == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_status_invalid");
        }

        UserEntity target = userMapper.selectByIdForUpdate(userId);
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_not_found");
        }

        if (targetStatus == UserStatus.DISABLED
                && target.getRole() == UserRole.SUPER_ADMIN
                && target.getStatus() == UserStatus.ACTIVE) {
            ensureAnotherActiveSuperAdmin();
        }

        Instant now = clock.instant();
        target.setStatus(targetStatus);
        target.setUpdatedAt(now);
        userMapper.updateById(target);

        if (targetStatus == UserStatus.DISABLED) {
            // 停用账号必须同事务批量吊销全部未撤销会话，确保既有 Cookie 立即失效
            authSessionPort.revokeAllByUserId(target.getId(), now);
        }
        evictUserSnapshotAfterCommit(target.getId());

        return buildSingleUserResponse(target);
    }

    /**
     * 读取指定用户的活跃部门列表及已授权管辖部门 ID 列表（供 AuthService 拼装 /me 响应）。
     */
    @SuppressWarnings("null")
    public UserOrgMembership getUserOrgMembership(String userId) {
        OrgRelations relations = loadOrgRelations(List.of(userId));
        List<UserDepartmentItem> depts = relations.departments().getOrDefault(userId, List.of());
        List<String> managedIds = relations.scopes().getOrDefault(userId, List.of()).stream()
                .map(DeptAdminScopeResponse::departmentId)
                .toList();
        return new UserOrgMembership(depts, managedIds);
    }

    /**
     * 读取全部活跃的非生产 Mock 账号及其部门、管辖范围。
     */
    @SuppressWarnings("null")
    public List<OrgUserResponse> listActiveMockUsers() {
        return listActiveAccounts(true);
    }

    /**
     * 读取测试环境可选择的全部活跃账号及其部门、管辖范围。
     */
    @SuppressWarnings("null")
    public List<OrgUserResponse> listActiveAccounts() {
        return listActiveAccounts(false);
    }

    @SuppressWarnings("null")
    private List<OrgUserResponse> listActiveAccounts(boolean mockOnly) {
        LambdaQueryWrapper<UserEntity> query = new LambdaQueryWrapper<UserEntity>()
                .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                .isNull(UserEntity::getDeletedAt)
                .orderByAsc(UserEntity::getEmployeeNo)
                .orderByAsc(UserEntity::getId);
        if (mockOnly) {
            query.eq(UserEntity::getAuthProvider, "mock");
        }
        List<UserEntity> rows = userMapper.selectList(
                query);
        List<String> userIds = rows.stream().map(UserEntity::getId).toList();
        OrgRelations relations = loadOrgRelations(userIds);
        return rows.stream().map(row -> buildOrgUserResponse(row, relations)).toList();
    }

    private OrgUserResponse buildSingleUserResponse(UserEntity row) {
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

    private Map<String, Long> loadDepartmentActiveUserCounts() {
        Map<String, Long> counts = new HashMap<>();
        for (UserDepartmentMapper.DepartmentUserCount row :
                userDepartmentMapper.countActiveUsersByDepartment()) {
            counts.put(row.departmentId(), row.userCount());
        }
        return counts;
    }

    @SuppressWarnings("null")
    private OrgRelations loadOrgRelations(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return new OrgRelations(Map.of(), Map.of());
        }
        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getUserId, userIds)
                        .orderByDesc(UserDepartmentEntity::getPrimaryDepartment));
        List<DeptAdminScopeEntity> scopeEntities = deptAdminScopeMapper.selectList(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .in(DeptAdminScopeEntity::getUserId, userIds));

        Set<String> departmentIds = new HashSet<>();
        for (UserDepartmentEntity m : memberships) {
            departmentIds.add(m.getDepartmentId());
        }
        for (DeptAdminScopeEntity s : scopeEntities) {
            departmentIds.add(s.getDepartmentId());
        }
        Map<String, DepartmentEntity> deptMap = new HashMap<>();
        if (!departmentIds.isEmpty()) {
            List<DepartmentEntity> activeDepts = departmentMapper.selectList(
                    new LambdaQueryWrapper<DepartmentEntity>()
                            .in(DepartmentEntity::getId, departmentIds)
                            .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
            for (DepartmentEntity d : activeDepts) {
                deptMap.put(d.getId(), d);
            }
        }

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

    @SuppressWarnings("null")
    private void ensureActiveDepartmentsExist(List<ManagedDepartmentInput> effectiveScopes) {
        if (effectiveScopes.isEmpty()) {
            return;
        }
        List<String> requestedDeptIds = effectiveScopes.stream().map(ManagedDepartmentInput::departmentId).toList();
        List<DepartmentEntity> activeDepts = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .in(DepartmentEntity::getId, requestedDeptIds)
                        .eq(DepartmentEntity::getStatus, DepartmentStatus.ACTIVE));
        if (activeDepts.size() != requestedDeptIds.size()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "department_not_found");
        }
    }

    @SuppressWarnings("null")
    private void replaceDeptAdminScopes(
            String targetUserId,
            String grantedByUserId,
            List<ManagedDepartmentInput> effectiveScopes,
            Instant now) {
        deptAdminScopeMapper.delete(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .eq(DeptAdminScopeEntity::getUserId, targetUserId));
        if (effectiveScopes.isEmpty()) {
            return;
        }
        List<DeptAdminScopeEntity> entities = new ArrayList<>(effectiveScopes.size());
        for (ManagedDepartmentInput scope : effectiveScopes) {
            DeptAdminScopeEntity entity = new DeptAdminScopeEntity();
            entity.setUserId(targetUserId);
            entity.setDepartmentId(scope.departmentId());
            entity.setIncludeSubdepartments(scope.includeSubdepartments());
            entity.setGrantedBy(grantedByUserId);
            entity.setCreatedAt(now);
            entities.add(entity);
        }
        for (int start = 0; start < entities.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, entities.size());
            deptAdminScopeMapper.insertBatch(entities.subList(start, end));
        }
    }

    @SuppressWarnings("null")
    private void requireActiveSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        Instant now = clock.instant();
        UserEntity user =
                userMapper.selectActiveUserBySession(actor.user().id(), actor.sessionId(), now);
        if (user == null || user.getRole() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    private void evictUserSnapshotAfterCommit(String userId) {
        if (eventPublisher == null) {
            return;
        }
        eventPublisher.publishEvent(new UserAccessChangedEvent(userId));
    }

    private void ensureAnotherActiveSuperAdmin() {
        long count = userMapper.countActiveSuperAdminsForUpdate();
        if (count <= 1) {
            throw new DomainException(HttpStatus.CONFLICT, "last_super_admin_protected");
        }
    }

    private static List<ManagedDepartmentInput> validateScopeInputs(
            UserRole role, List<ManagedDepartmentInput> managedDepartments) {
        if (role != UserRole.DEPT_ADMIN) {
            return List.of();
        }
        if (managedDepartments == null || managedDepartments.isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "dept_admin_departments_required");
        }
        Set<String> seen = new HashSet<>();
        List<ManagedDepartmentInput> cleaned = new ArrayList<>();
        for (ManagedDepartmentInput item : managedDepartments) {
            String deptId = item.departmentId() != null ? item.departmentId().trim() : "";
            if (deptId.isEmpty()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "dept_admin_departments_required");
            }
            if (!seen.add(deptId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "duplicate_department_scope");
            }
            cleaned.add(new ManagedDepartmentInput(deptId, item.includeSubdepartments()));
        }
        return cleaned;
    }
}
