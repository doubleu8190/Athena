package com.athena.org.service;

import com.athena.auth.model.AuthModels.UserDepartmentItem;
import com.athena.auth.model.AuthModels.UserOrgMembership;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.Ids;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.DepartmentResponse;
import com.athena.org.model.OrgModels.DeptAdminScopeResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.security.model.AuthContext;
import com.athena.security.model.UserRole;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.org.client.FeishuClient;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;

/**
 * 超级管理员专属组织树管理、用户角色分权、启停吊销与飞书通讯录同步应用服务。
 */
@Service
public class OrgService {

    public static final int MAX_DEPARTMENT_DEPTH = 64;
    public static final int MAX_DEPARTMENT_PATH_LENGTH = 2048;
    private static final String STATUS_ACTIVE = "active";
    private static final String STATUS_DISABLED = "disabled";
    private static final String STATUS_ARCHIVED = "archived";
    private static final String MOCK_DEPT_EXTERNAL_PREFIX = "mock_dept_";

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final AuthSessionMapper authSessionMapper;
    private final FeishuClient feishuClient;
    private final Clock clock;

    @Autowired
    public OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionMapper authSessionMapper,
            FeishuClient feishuClient) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                authSessionMapper,
                feishuClient,
                Clock.systemUTC());
    }

    OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionMapper authSessionMapper,
            FeishuClient feishuClient,
            Clock clock) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.authSessionMapper = authSessionMapper;
        this.feishuClient = feishuClient;
        this.clock = clock;
    }

    /**
     * 按物化路径与排序索引返回组织部门树列表（含各部门活跃人数）。
     */
    public DepartmentListResponse listDepartments(AuthContext actor, boolean includeArchived) {
        requireActiveSuperAdmin(actor);
        LambdaQueryWrapper<DepartmentEntity> query = new LambdaQueryWrapper<DepartmentEntity>()
                .orderByAsc(DepartmentEntity::getPath)
                .orderByAsc(DepartmentEntity::getOrderIndex)
                .orderByAsc(DepartmentEntity::getId);
        if (!includeArchived) {
            query.eq(DepartmentEntity::getStatus, STATUS_ACTIVE);
        }
        List<DepartmentEntity> rows = departmentMapper.selectList(query);
        Map<String, Long> userCountMap = loadDepartmentActiveUserCounts();

        List<DepartmentResponse> items = rows.stream()
                .map(row -> new DepartmentResponse(
                        row.getId(),
                        row.getExternalId(),
                        row.getParentId(),
                        row.getName(),
                        row.getPath(),
                        row.getOrderIndex() != null ? row.getOrderIndex() : 0,
                        row.getStatus(),
                        userCountMap.getOrDefault(row.getId(), 0L),
                        row.getSyncedAt(),
                        row.getCreatedAt(),
                        row.getUpdatedAt()))
                .toList();
        return new DepartmentListResponse(items);
    }

    /**
     * 分页检索企业用户，支持按部门子树、角色、状态与关键词筛选。
     */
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
            DepartmentEntity targetDept = departmentMapper.selectById(cleanedDept);
            if (targetDept == null) {
                return new OrgUserListResponse(List.of(), 0L, page, pageSize);
            }
            List<String> matchedDeptIds;
            if (includeSubdepartments) {
                LambdaQueryWrapper<DepartmentEntity> deptQuery = new LambdaQueryWrapper<DepartmentEntity>()
                        .likeRight(DepartmentEntity::getPath, targetDept.getPath());
                if (STATUS_ACTIVE.equals(targetDept.getStatus())) {
                    deptQuery.eq(DepartmentEntity::getStatus, STATUS_ACTIVE);
                }
                matchedDeptIds = departmentMapper.selectList(deptQuery).stream()
                        .map(DepartmentEntity::getId)
                        .toList();
            } else {
                matchedDeptIds = List.of(targetDept.getId());
            }
            if (matchedDeptIds.isEmpty()) {
                return new OrgUserListResponse(List.of(), 0L, page, pageSize);
            }
            List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                    new LambdaQueryWrapper<UserDepartmentEntity>()
                            .in(UserDepartmentEntity::getDepartmentId, matchedDeptIds));
            filteredUserIds = new LinkedHashSet<>();
            for (UserDepartmentEntity m : memberships) {
                filteredUserIds.add(m.getUserId());
            }
            if (filteredUserIds.isEmpty()) {
                return new OrgUserListResponse(List.of(), 0L, page, pageSize);
            }
        }

        LambdaQueryWrapper<UserEntity> userQuery = new LambdaQueryWrapper<UserEntity>()
                .isNull(UserEntity::getDeletedTime);
        if (filteredUserIds != null) {
            userQuery.in(UserEntity::getId, filteredUserIds);
        }
        if (roleFilter != null && !roleFilter.isBlank()) {
            UserRole parsedRole = parseRoleOrThrow(roleFilter);
            userQuery.eq(UserEntity::getRole, parsedRole.value());
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            String normalizedStatus = parseStatusOrThrow(statusFilter);
            userQuery.eq(UserEntity::getStatus, normalizedStatus);
        }
        if (query != null && !query.isBlank()) {
            String q = query.trim();
            userQuery.and(w -> w.like(UserEntity::getDisplayName, q)
                    .or()
                    .like(UserEntity::getEmail, q)
                    .or()
                    .like(UserEntity::getEmployeeNo, q));
        }

        Long totalRaw = userMapper.selectCount(userQuery);
        long total = totalRaw != null ? totalRaw : 0L;
        if (total == 0L) {
            return new OrgUserListResponse(List.of(), 0L, page, pageSize);
        }

        int offset = Math.max(0, (page - 1) * pageSize);
        userQuery.orderByAsc(UserEntity::getCreatedAt)
                .orderByAsc(UserEntity::getId)
                .last("LIMIT " + pageSize + " OFFSET " + offset);
        List<UserEntity> pageRows = userMapper.selectList(userQuery);
        List<String> userIds = pageRows.stream().map(UserEntity::getId).toList();
        OrgRelations relations = loadOrgRelations(userIds);

        List<OrgUserResponse> items = pageRows.stream()
                .map(row -> buildOrgUserResponse(row, relations))
                .toList();
        return new OrgUserListResponse(items, total, page, pageSize);
    }

    /**
     * 设置用户角色及部门管理范围，在写事务内锁定复核超管与最后一位超管保护。
     */
    @Transactional(rollbackFor = Exception.class)
    public OrgUserResponse updateUserRole(
            AuthContext actor,
            String userId,
            String roleValue,
            List<ManagedDepartmentInput> managedDepartments) {
        requireActiveSuperAdmin(actor);

        UserRole targetRole = parseRoleOrThrow(roleValue);
        List<ManagedDepartmentInput> effectiveScopes =
                validateScopeInputs(targetRole, managedDepartments);

        if (!effectiveScopes.isEmpty()) {
            List<String> requestedDeptIds =
                    effectiveScopes.stream().map(ManagedDepartmentInput::departmentId).toList();
            List<DepartmentEntity> activeDepts = departmentMapper.selectList(
                    new LambdaQueryWrapper<DepartmentEntity>()
                            .in(DepartmentEntity::getId, requestedDeptIds)
                            .eq(DepartmentEntity::getStatus, STATUS_ACTIVE));
            if (activeDepts.size() != requestedDeptIds.size()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "department_not_found");
            }
        }

        UserEntity target = userMapper.selectByIdForUpdate(userId);
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_not_found");
        }

        // 防止将系统内最后一位活跃超级管理员降权，导致管理后台锁死
        if (UserRole.SUPER_ADMIN.value().equals(target.getRole())
                && STATUS_ACTIVE.equals(target.getStatus())
                && targetRole != UserRole.SUPER_ADMIN) {
            ensureAnotherActiveSuperAdmin();
        }

        Instant now = clock.instant();
        target.setRole(targetRole.value());
        target.setUpdatedAt(now);
        userMapper.updateById(target);

        deptAdminScopeMapper.delete(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .eq(DeptAdminScopeEntity::getUserId, target.getId()));
        for (ManagedDepartmentInput scope : effectiveScopes) {
            DeptAdminScopeEntity entity = new DeptAdminScopeEntity();
            entity.setUserId(target.getId());
            entity.setDepartmentId(scope.departmentId());
            entity.setIncludeSubdepartments(scope.includeSubdepartments());
            entity.setGrantedBy(actor.user().id());
            entity.setCreatedAt(now);
            deptAdminScopeMapper.insert(entity);
        }

        OrgRelations relations = loadOrgRelations(List.of(target.getId()));
        return buildOrgUserResponse(target, relations);
    }

    /**
     * 启用或停用用户；停用时同事务吊销其全部活跃会话并保护最后一位活跃超管。
     */
    @Transactional(rollbackFor = Exception.class)
    public OrgUserResponse updateUserStatus(AuthContext actor, String userId, String statusValue) {
        requireActiveSuperAdmin(actor);
        String targetStatus = parseStatusOrThrow(statusValue);

        UserEntity target = userMapper.selectByIdForUpdate(userId);
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_not_found");
        }

        if (STATUS_DISABLED.equals(targetStatus)
                && UserRole.SUPER_ADMIN.value().equals(target.getRole())
                && STATUS_ACTIVE.equals(target.getStatus())) {
            ensureAnotherActiveSuperAdmin();
        }

        Instant now = clock.instant();
        target.setStatus(targetStatus);
        target.setUpdatedAt(now);
        userMapper.updateById(target);

        if (STATUS_DISABLED.equals(targetStatus)) {
            // 停用账号必须同事务批量吊销全部未撤销会话，确保既有 Cookie 立即失效
            authSessionMapper.revokeAllByUserId(target.getId(), now);
        }

        OrgRelations relations = loadOrgRelations(List.of(target.getId()));
        return buildOrgUserResponse(target, relations);
    }

    /**
     * 手动触发飞书通讯录组织树与员工同步；未启用飞书时返回 409 feishu_not_enabled。
     */
    @Transactional(rollbackFor = Exception.class)
    public FeishuSyncResponse syncFromFeishu(AuthContext actor) {
        requireActiveSuperAdmin(actor);
        return doSyncFromFeishu(actor);
    }

    /**
     * 离线运维 CLI 专用：绕过 HTTP 会话校验，以系统级身份执行飞书通讯录组织树原子同步。
     */
    @Transactional(rollbackFor = Exception.class)
    public FeishuSyncResponse syncFromFeishuSystem() {
        return doSyncFromFeishu(null);
    }

    private FeishuSyncResponse doSyncFromFeishu(AuthContext actor) {
        if (!feishuClient.isEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }

        List<RemoteDepartment> remoteDepartments = feishuClient.listDepartments();
        // 在任何数据库写入前于内存中完成环路检测与拓扑排序
        List<RemoteDepartment> orderedDepartments =
                validateAndOrderDepartments(remoteDepartments);

        List<String> deptIdsToQuery = new ArrayList<>();
        deptIdsToQuery.add("0");
        for (RemoteDepartment dept : orderedDepartments) {
            if (!deptIdsToQuery.contains(dept.externalId())) {
                deptIdsToQuery.add(dept.externalId());
            }
        }
        List<RemoteEmployee> collectedEmployees = new ArrayList<>();
        for (String deptExtId : deptIdsToQuery) {
            collectedEmployees.addAll(feishuClient.listDepartmentUsers(deptExtId));
        }

        MergedEmployees merged = mergeRemoteEmployees(collectedEmployees);
        Instant now = clock.instant();

        // 若由 HTTP 会话触发，写事务内再次复核操作者超管会话，防止拉取期间被降权或撤销
        if (actor != null) {
            requireActiveSuperAdmin(actor);
        }

        List<DepartmentEntity> existingDepartments = departmentMapper.selectList(null);
        List<UserEntity> nonDeletedUsers = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>().isNull(UserEntity::getDeletedTime));

        // 空名单熔断保护，防止飞书权限误配导致存量组织树被清空或全员误吊销
        boolean hasActiveNonMockDept = existingDepartments.stream()
                .anyMatch(d -> STATUS_ACTIVE.equals(d.getStatus())
                        && d.getExternalId() != null
                        && !d.getExternalId().startsWith(MOCK_DEPT_EXTERNAL_PREFIX));
        if (orderedDepartments.isEmpty() && hasActiveNonMockDept) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "empty_remote_departments");
        }

        boolean hasActiveFeishuUser = nonDeletedUsers.stream()
                .anyMatch(u -> "feishu".equals(u.getAuthProvider()) && STATUS_ACTIVE.equals(u.getStatus()));
        if (merged.active().isEmpty() && merged.inactive().isEmpty() && hasActiveFeishuUser) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "empty_remote_employees");
        }

        Map<String, DepartmentEntity> existingByExt = new LinkedHashMap<>();
        for (DepartmentEntity d : existingDepartments) {
            existingByExt.put(d.getExternalId(), d);
        }

        Map<String, String> extToLocalId = new HashMap<>();
        Map<String, String> localIdToPath = new HashMap<>();
        Set<String> remoteExtIds = new HashSet<>();
        for (RemoteDepartment remote : orderedDepartments) {
            DepartmentEntity existing = existingByExt.get(remote.externalId());
            String localId = existing != null ? existing.getId() : Ids.newId("dept");
            extToLocalId.put(remote.externalId(), localId);
            remoteExtIds.add(remote.externalId());
        }

        int departmentsUpserted = 0;
        for (RemoteDepartment remote : orderedDepartments) {
            String localId = extToLocalId.get(remote.externalId());
            String parentLocalId = remote.parentExternalId() != null
                    ? extToLocalId.get(remote.parentExternalId())
                    : null;
            String path = parentLocalId == null
                    ? "/" + localId + "/"
                    : localIdToPath.get(parentLocalId) + localId + "/";
            if (path.length() > MAX_DEPARTMENT_PATH_LENGTH) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "department_path_too_long");
            }
            localIdToPath.put(localId, path);

            DepartmentEntity existing = existingByExt.get(remote.externalId());
            if (existing == null) {
                DepartmentEntity created = new DepartmentEntity();
                created.setId(localId);
                created.setExternalId(remote.externalId());
                created.setParentId(parentLocalId);
                created.setName(remote.name());
                created.setPath(path);
                created.setOrderIndex(remote.orderIndex());
                created.setStatus(STATUS_ACTIVE);
                created.setSyncedAt(now);
                created.setCreatedAt(now);
                created.setUpdatedAt(now);
                departmentMapper.insert(created);
                existingByExt.put(remote.externalId(), created);
            } else {
                existing.setParentId(parentLocalId);
                existing.setName(remote.name());
                existing.setPath(path);
                existing.setOrderIndex(remote.orderIndex());
                existing.setStatus(STATUS_ACTIVE);
                existing.setSyncedAt(now);
                existing.setUpdatedAt(now);
                departmentMapper.updateById(existing);
            }
            departmentsUpserted++;
        }

        int departmentsArchived = 0;
        for (Map.Entry<String, DepartmentEntity> entry : existingByExt.entrySet()) {
            String extId = entry.getKey();
            DepartmentEntity dept = entry.getValue();
            if (!remoteExtIds.contains(extId)
                    && (extId == null || !extId.startsWith(MOCK_DEPT_EXTERNAL_PREFIX))
                    && !STATUS_ARCHIVED.equals(dept.getStatus())) {
                dept.setStatus(STATUS_ARCHIVED);
                dept.setUpdatedAt(now);
                departmentMapper.updateById(dept);
                departmentsArchived++;
            }
        }

        Map<String, UserEntity> byUnionId = new HashMap<>();
        Map<String, UserEntity> byOpenId = new HashMap<>();
        Map<String, String> emailOwnerId = new HashMap<>();
        for (UserEntity u : nonDeletedUsers) {
            if (u.getExternalUnionId() != null) {
                byUnionId.put(u.getExternalUnionId(), u);
            }
            if (u.getExternalOpenId() != null) {
                byOpenId.put(u.getExternalOpenId(), u);
            }
            if (u.getEmail() != null) {
                emailOwnerId.put(u.getEmail(), u.getId());
            }
        }

        Set<String> syncedActiveUserIds = new HashSet<>();
        int usersUpserted = 0;
        for (RemoteEmployee emp : merged.active()) {
            UserEntity matched = matchEmployee(emp, byUnionId, byOpenId);
            if (matched != null && !"feishu".equals(matched.getAuthProvider())) {
                continue;
            }
            String normalizedEmail = normalizeOptionalEmail(emp.email());
            UserEntity userRow;
            if (matched != null) {
                userRow = matched;
                if (emp.unionId() != null) {
                    userRow.setExternalUnionId(emp.unionId());
                    byUnionId.put(emp.unionId(), userRow);
                }
                if (emp.openId() != null) {
                    userRow.setExternalOpenId(emp.openId());
                    byOpenId.put(emp.openId(), userRow);
                }
                if (emp.name() != null) {
                    userRow.setDisplayName(emp.name());
                }
                if (normalizedEmail != null) {
                    String owner = emailOwnerId.get(normalizedEmail);
                    if (owner == null || owner.equals(userRow.getId())) {
                        if (userRow.getEmail() != null && !userRow.getEmail().equals(normalizedEmail)) {
                            emailOwnerId.remove(userRow.getEmail());
                        }
                        userRow.setEmail(normalizedEmail);
                        emailOwnerId.put(normalizedEmail, userRow.getId());
                    }
                }
                userRow.setEmployeeNo(emp.employeeNo());
                userRow.setAvatarUrl(emp.avatarUrl());
                userRow.setJobTitle(emp.jobTitle());
                userRow.setStatus(STATUS_ACTIVE);
                userRow.setLastSyncedAt(now);
                userRow.setUpdatedAt(now);
                userMapper.updateById(userRow);
            } else {
                String safeEmail = (normalizedEmail != null && !emailOwnerId.containsKey(normalizedEmail))
                        ? normalizedEmail
                        : null;
                userRow = new UserEntity();
                userRow.setId(Ids.newId("usr"));
                userRow.setEmail(safeEmail);
                userRow.setDisplayName(emp.name());
                userRow.setStatus(STATUS_ACTIVE);
                userRow.setRole(UserRole.MEMBER.value());
                userRow.setAuthProvider("feishu");
                userRow.setExternalUnionId(emp.unionId());
                userRow.setExternalOpenId(emp.openId());
                userRow.setEmployeeNo(emp.employeeNo());
                userRow.setAvatarUrl(emp.avatarUrl());
                userRow.setJobTitle(emp.jobTitle());
                userRow.setLastSyncedAt(now);
                userRow.setCreatedAt(now);
                userRow.setUpdatedAt(now);
                userMapper.insert(userRow);
                if (emp.unionId() != null) {
                    byUnionId.put(emp.unionId(), userRow);
                }
                if (emp.openId() != null) {
                    byOpenId.put(emp.openId(), userRow);
                }
                if (safeEmail != null) {
                    emailOwnerId.put(safeEmail, userRow.getId());
                }
            }

            userDepartmentMapper.delete(
                    new LambdaQueryWrapper<UserDepartmentEntity>()
                            .eq(UserDepartmentEntity::getUserId, userRow.getId()));
            List<String> resolvedDeptIds = new ArrayList<>();
            if (emp.departmentExternalIds() != null) {
                for (String extDeptId : emp.departmentExternalIds()) {
                    String localDeptId = extToLocalId.get(extDeptId);
                    if (localDeptId != null && !resolvedDeptIds.contains(localDeptId)) {
                        resolvedDeptIds.add(localDeptId);
                    }
                }
            }
            for (int idx = 0; idx < resolvedDeptIds.size(); idx++) {
                UserDepartmentEntity ud = new UserDepartmentEntity();
                ud.setUserId(userRow.getId());
                ud.setDepartmentId(resolvedDeptIds.get(idx));
                ud.setIsPrimary(idx == 0);
                userDepartmentMapper.insert(ud);
            }
            syncedActiveUserIds.add(userRow.getId());
            usersUpserted++;
        }

        // 离职/停用飞书用户自动停用并同事务吊销全部活跃会话
        int usersDisabled = 0;
        Set<String> revokeUserIds = new LinkedHashSet<>();
        for (UserEntity row : nonDeletedUsers) {
            if (!"feishu".equals(row.getAuthProvider()) || syncedActiveUserIds.contains(row.getId())) {
                continue;
            }
            if (STATUS_ACTIVE.equals(row.getStatus())) {
                row.setStatus(STATUS_DISABLED);
                row.setLastSyncedAt(now);
                row.setUpdatedAt(now);
                userMapper.updateById(row);
                usersDisabled++;
                revokeUserIds.add(row.getId());
            }
        }
        for (RemoteEmployee inactiveEmp : merged.inactive()) {
            UserEntity matched = matchEmployee(inactiveEmp, byUnionId, byOpenId);
            if (matched != null
                    && "feishu".equals(matched.getAuthProvider())
                    && !syncedActiveUserIds.contains(matched.getId())) {
                if (!STATUS_DISABLED.equals(matched.getStatus())) {
                    matched.setStatus(STATUS_DISABLED);
                    matched.setLastSyncedAt(now);
                    matched.setUpdatedAt(now);
                    userMapper.updateById(matched);
                    usersDisabled++;
                }
                revokeUserIds.add(matched.getId());
            }
        }

        int sessionsRevoked = 0;
        for (String uid : revokeUserIds) {
            sessionsRevoked += authSessionMapper.revokeAllByUserId(uid, now);
        }

        return new FeishuSyncResponse(
                departmentsUpserted,
                departmentsArchived,
                usersUpserted,
                usersDisabled,
                sessionsRevoked,
                now);
    }

    /**
     * 读取指定用户的活跃部门列表及已授权管辖部门 ID 列表（供 AuthService 拼装 /me 响应）。
     */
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
    public List<OrgUserResponse> listActiveMockUsers() {
        List<UserEntity> rows = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getAuthProvider, "mock")
                        .eq(UserEntity::getStatus, STATUS_ACTIVE)
                        .isNull(UserEntity::getDeletedTime)
                        .orderByAsc(UserEntity::getEmployeeNo)
                        .orderByAsc(UserEntity::getId));
        List<String> userIds = rows.stream().map(UserEntity::getId).toList();
        OrgRelations relations = loadOrgRelations(userIds);
        return rows.stream().map(row -> buildOrgUserResponse(row, relations)).toList();
    }

    /**
     * 在内存中执行部门树去重、环路检测与深度校验，并按父先于子拓扑排序。
     */
    public static List<RemoteDepartment> validateAndOrderDepartments(
            List<RemoteDepartment> departments) {
        Map<String, RemoteDepartment> activeByExt = new LinkedHashMap<>();
        for (RemoteDepartment dept : departments) {
            if (dept.isDeleted()) {
                continue;
            }
            String extId = dept.externalId() != null ? dept.externalId().trim() : "";
            if (extId.isEmpty()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "department_external_id_empty");
            }
            if (activeByExt.containsKey(extId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "duplicate_department_external_id");
            }
            String parentExt =
                    dept.parentExternalId() != null && !dept.parentExternalId().isBlank()
                            ? dept.parentExternalId().trim()
                            : null;
            if ("0".equals(parentExt)) {
                parentExt = null;
            }
            String rawName = dept.name() != null ? dept.name().trim() : "";
            String name = rawName.isEmpty() ? extId : rawName;
            if (name.length() > 120) {
                name = name.substring(0, 120);
            }
            activeByExt.put(
                    extId,
                    new RemoteDepartment(extId, parentExt, name, dept.orderIndex(), false));
        }

        // 三色/深度记忆化沿父指针向上追溯，精确识别自环与任意长度环路
        Map<String, Integer> depths = new HashMap<>();
        for (String extId : activeByExt.keySet()) {
            if (depths.containsKey(extId)) {
                continue;
            }
            List<String> chain = new ArrayList<>();
            Set<String> visiting = new HashSet<>();
            String current = extId;
            while (current != null && activeByExt.containsKey(current) && !depths.containsKey(current)) {
                if (!visiting.add(current)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "department_cycle_detected");
                }
                chain.add(current);
                String parent = activeByExt.get(current).parentExternalId();
                current = (parent != null && activeByExt.containsKey(parent)) ? parent : null;
            }
            int baseDepth = current != null && depths.containsKey(current) ? depths.get(current) : 0;
            for (int i = chain.size() - 1, offset = 1; i >= 0; i--, offset++) {
                int nodeDepth = baseDepth + offset;
                if (nodeDepth > MAX_DEPARTMENT_DEPTH) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "department_depth_exceeded");
                }
                depths.put(chain.get(i), nodeDepth);
            }
        }

        List<String> orderedIds = new ArrayList<>(activeByExt.keySet());
        orderedIds.sort(
                Comparator.comparingInt((String id) -> depths.get(id))
                        .thenComparingInt(id -> activeByExt.get(id).orderIndex())
                        .thenComparing(id -> id));
        return orderedIds.stream().map(activeByExt::get).toList();
    }

    private void requireActiveSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        Instant now = clock.instant();
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, actor.sessionId())
                        .eq(AuthSessionEntity::getUserId, actor.user().id())
                        .isNull(AuthSessionEntity::getRevokedTime)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, actor.user().id())
                        .eq(UserEntity::getStatus, STATUS_ACTIVE)
                        .isNull(UserEntity::getDeletedTime));
        if (user == null || !UserRole.SUPER_ADMIN.value().equals(user.getRole())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    private void ensureAnotherActiveSuperAdmin() {
        long count = userMapper.countActiveSuperAdminsForUpdate();
        if (count <= 1) {
            throw new DomainException(HttpStatus.CONFLICT, "last_super_admin_protected");
        }
    }

    private Map<String, Long> loadDepartmentActiveUserCounts() {
        List<UserEntity> activeUsers = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getStatus, STATUS_ACTIVE)
                        .isNull(UserEntity::getDeletedTime));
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

    private record OrgRelations(
            Map<String, List<UserDepartmentItem>> departments,
            Map<String, List<DeptAdminScopeResponse>> scopes) {}

    private OrgRelations loadOrgRelations(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return new OrgRelations(Map.of(), Map.of());
        }
        List<DepartmentEntity> activeDepts = departmentMapper.selectList(
                new LambdaQueryWrapper<DepartmentEntity>()
                        .eq(DepartmentEntity::getStatus, STATUS_ACTIVE)
                        .orderByAsc(DepartmentEntity::getPath)
                        .orderByAsc(DepartmentEntity::getOrderIndex)
                        .orderByAsc(DepartmentEntity::getId));
        Map<String, DepartmentEntity> deptMap = new LinkedHashMap<>();
        for (DepartmentEntity d : activeDepts) {
            deptMap.put(d.getId(), d);
        }

        List<UserDepartmentEntity> memberships = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .in(UserDepartmentEntity::getUserId, userIds)
                        .orderByDesc(UserDepartmentEntity::getIsPrimary));
        Map<String, List<UserDepartmentItem>> deptGrouped = new HashMap<>();
        for (UserDepartmentEntity m : memberships) {
            DepartmentEntity dept = deptMap.get(m.getDepartmentId());
            if (dept != null) {
                deptGrouped.computeIfAbsent(m.getUserId(), k -> new ArrayList<>())
                        .add(new UserDepartmentItem(
                                dept.getId(),
                                dept.getName(),
                                dept.getPath(),
                                Boolean.TRUE.equals(m.getIsPrimary())));
            }
        }

        List<DeptAdminScopeEntity> scopeEntities = deptAdminScopeMapper.selectList(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .in(DeptAdminScopeEntity::getUserId, userIds));
        Map<String, List<DeptAdminScopeResponse>> scopeGrouped = new HashMap<>();
        for (DeptAdminScopeEntity s : scopeEntities) {
            DepartmentEntity dept = deptMap.get(s.getDepartmentId());
            if (dept != null) {
                scopeGrouped.computeIfAbsent(s.getUserId(), k -> new ArrayList<>())
                        .add(new DeptAdminScopeResponse(
                                dept.getId(),
                                dept.getName(),
                                dept.getPath(),
                                Boolean.TRUE.equals(s.getIncludeSubdepartments())));
            }
        }
        return new OrgRelations(deptGrouped, scopeGrouped);
    }

    private static OrgUserResponse buildOrgUserResponse(UserEntity row, OrgRelations relations) {
        List<UserDepartmentItem> depts = relations.departments().getOrDefault(row.getId(), List.of());
        List<DeptAdminScopeResponse> scopes = relations.scopes().getOrDefault(row.getId(), List.of());
        List<String> managedIds = scopes.stream().map(DeptAdminScopeResponse::departmentId).toList();
        return new OrgUserResponse(
                row.getId(),
                row.getEmail(),
                row.getDisplayName(),
                UserRole.fromValue(row.getRole()),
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

    private static String parseStatusOrThrow(String raw) {
        String normalized = raw != null ? raw.trim() : "";
        if (!STATUS_ACTIVE.equals(normalized) && !STATUS_DISABLED.equals(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_status_invalid");
        }
        return normalized;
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

    private record MergedEmployees(List<RemoteEmployee> active, List<RemoteEmployee> inactive) {}

    private static MergedEmployees mergeRemoteEmployees(List<RemoteEmployee> employees) {
        Map<String, RemoteEmployee> merged = new LinkedHashMap<>();
        Map<String, String> openToKey = new HashMap<>();
        for (RemoteEmployee emp : employees) {
            if (emp.unionId() == null && emp.openId() == null) {
                continue;
            }
            String key = emp.unionId() != null
                    ? "u:" + emp.unionId()
                    : openToKey.getOrDefault(emp.openId(), "o:" + emp.openId());
            if (emp.unionId() != null && emp.openId() != null) {
                String priorOpenKey = "o:" + emp.openId();
                if (merged.containsKey(priorOpenKey) && !key.equals(priorOpenKey)) {
                    RemoteEmployee prior = merged.remove(priorOpenKey);
                    RemoteEmployee existingByUnion = merged.get(key);
                    merged.put(
                            key,
                            existingByUnion == null
                                    ? prior
                                    : combineEmployees(existingByUnion, prior));
                }
                openToKey.put(emp.openId(), key);
            }
            RemoteEmployee existing = merged.get(key);
            merged.put(key, existing == null ? emp : combineEmployees(existing, emp));
        }
        List<RemoteEmployee> active = new ArrayList<>();
        List<RemoteEmployee> inactive = new ArrayList<>();
        for (RemoteEmployee emp : merged.values()) {
            if (emp.isActive()) {
                active.add(emp);
            } else {
                inactive.add(emp);
            }
        }
        return new MergedEmployees(active, inactive);
    }

    private static RemoteEmployee combineEmployees(RemoteEmployee base, RemoteEmployee incoming) {
        List<String> combinedDepts = new ArrayList<>();
        if (base.departmentExternalIds() != null) {
            combinedDepts.addAll(base.departmentExternalIds());
        }
        if (incoming.departmentExternalIds() != null) {
            for (String deptExtId : incoming.departmentExternalIds()) {
                if (!combinedDepts.contains(deptExtId)) {
                    combinedDepts.add(deptExtId);
                }
            }
        }
        return new RemoteEmployee(
                base.unionId() != null ? base.unionId() : incoming.unionId(),
                base.openId() != null ? base.openId() : incoming.openId(),
                base.name() != null ? base.name() : incoming.name(),
                base.email() != null ? base.email() : incoming.email(),
                base.employeeNo() != null ? base.employeeNo() : incoming.employeeNo(),
                base.avatarUrl() != null ? base.avatarUrl() : incoming.avatarUrl(),
                base.jobTitle() != null ? base.jobTitle() : incoming.jobTitle(),
                combinedDepts,
                base.isActive() && incoming.isActive());
    }

    private static UserEntity matchEmployee(
            RemoteEmployee emp,
            Map<String, UserEntity> byUnionId,
            Map<String, UserEntity> byOpenId) {
        if (emp.unionId() != null && byUnionId.containsKey(emp.unionId())) {
            return byUnionId.get(emp.unionId());
        }
        if (emp.openId() != null && byOpenId.containsKey(emp.openId())) {
            return byOpenId.get(emp.openId());
        }
        return null;
    }

    private static String normalizeOptionalEmail(String email) {
        if (email == null) {
            return null;
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > 320 || !candidate.contains("@")) {
            return null;
        }
        return candidate;
    }
}
