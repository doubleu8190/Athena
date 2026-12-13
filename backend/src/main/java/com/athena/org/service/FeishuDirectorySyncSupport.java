package com.athena.org.service;

import com.athena.common.Ids;
import com.athena.org.client.FeishuClient;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthSessionPort;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 飞书通讯录组织树拓扑校验、员工合并与原子落库同步协作者。
 */
final class FeishuDirectorySyncSupport {

    static final int MAX_DEPARTMENT_DEPTH = 64;
    static final int MAX_DEPARTMENT_PATH_LENGTH = 2048;
    private static final String MOCK_DEPT_EXTERNAL_PREFIX = "mock_dept_";

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final AuthSessionPort authSessionPort;
    private final FeishuClient feishuClient;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    private record MergedEmployees(List<RemoteEmployee> active, List<RemoteEmployee> inactive) {
    }

    private record EmployeeSyncResult(int upserted, int disabled, int sessionsRevoked) {
    }

    FeishuDirectorySyncSupport(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            AuthSessionPort authSessionPort,
            FeishuClient feishuClient,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.authSessionPort = authSessionPort;
        this.feishuClient = feishuClient;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    FeishuSyncResponse syncDirectory(Runnable preApplyGuard) {
        if (!feishuClient.isEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }
        List<RemoteDepartment> departments = validateAndOrderDepartments(feishuClient.listDepartments());
        Set<String> departmentIds = new LinkedHashSet<>();
        departmentIds.add("0");
        for (RemoteDepartment department : departments) {
            departmentIds.add(department.externalId());
        }
        List<RemoteEmployee> employees = new ArrayList<>();
        for (String departmentId : departmentIds) {
            employees.addAll(feishuClient.listDepartmentUsers(departmentId));
        }

        MergedEmployees merged = mergeRemoteEmployees(employees);
        return transactionTemplate.execute(
                status -> applyFeishuDirectory(preApplyGuard, departments, merged));
    }

    /**
     * 在内存中执行部门树去重、环路检测与深度校验，并按父先于子拓扑排序。
     */
    static List<RemoteDepartment> validateAndOrderDepartments(List<RemoteDepartment> departments) {
        Map<String, RemoteDepartment> activeByExt = normalizeActiveDepartments(departments);
        Map<String, Integer> depths = computeDepartmentDepths(activeByExt);
        List<String> orderedIds = new ArrayList<>(activeByExt.keySet());
        orderedIds.sort(
                Comparator.comparingInt((String id) -> depths.get(id))
                        .thenComparingInt(id -> activeByExt.get(id).orderIndex())
                        .thenComparing(id -> id));
        return orderedIds.stream().map(activeByExt::get).toList();
    }

    private static Map<String, RemoteDepartment> normalizeActiveDepartments(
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
            String parentExt = dept.parentExternalId() != null && !dept.parentExternalId().isBlank()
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
                    extId, new RemoteDepartment(extId, parentExt, name, dept.orderIndex(), false));
        }
        return activeByExt;
    }

    private static Map<String, Integer> computeDepartmentDepths(
            Map<String, RemoteDepartment> activeByExt) {
        // 三色/深度记忆化沿父指针向上追溯，精确识别自环与任意长度环路
        Map<String, Integer> depths = new HashMap<>();
        for (String extId : activeByExt.keySet()) {
            if (depths.containsKey(extId)) {
                continue;
            }
            List<String> chain = new ArrayList<>();
            Set<String> visiting = new HashSet<>();
            String current = extId;
            while (current != null
                    && activeByExt.containsKey(current)
                    && !depths.containsKey(current)) {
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
        return depths;
    }

    @SuppressWarnings("null")
    private FeishuSyncResponse applyFeishuDirectory(
            Runnable preApplyGuard,
            List<RemoteDepartment> orderedDepartments,
            MergedEmployees merged) {
        if (preApplyGuard != null) {
            preApplyGuard.run();
        }
        Instant now = clock.instant();
        List<DepartmentEntity> existingDepartments = departmentMapper.selectList(null);
        List<UserEntity> nonDeletedUsers = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>().isNull(UserEntity::getDeletedAt));

        enforceEmptyDirectoryCircuitBreakers(
                orderedDepartments, merged, existingDepartments, nonDeletedUsers);

        Map<String, DepartmentEntity> syncedDepartments = upsertFeishuDepartments(orderedDepartments,
                existingDepartments, now);
        int archived = archiveMissingDepartments(existingDepartments, syncedDepartments.keySet(), now);
        EmployeeSyncResult users = syncFeishuEmployees(merged, nonDeletedUsers, syncedDepartments, now);
        return new FeishuSyncResponse(
                syncedDepartments.size(),
                archived,
                users.upserted(),
                users.disabled(),
                users.sessionsRevoked(),
                now);
    }

    private static void enforceEmptyDirectoryCircuitBreakers(
            List<RemoteDepartment> orderedDepartments,
            MergedEmployees merged,
            List<DepartmentEntity> existingDepartments,
            List<UserEntity> nonDeletedUsers) {
        // 空名单熔断保护，防止飞书权限误配导致存量组织树被清空或全员误吊销
        boolean hasActiveNonMockDept = existingDepartments.stream()
                .anyMatch(
                        d -> d.getStatus() == DepartmentStatus.ACTIVE
                                && d.getExternalId() != null
                                && !d.getExternalId()
                                        .startsWith(MOCK_DEPT_EXTERNAL_PREFIX));
        if (orderedDepartments.isEmpty() && hasActiveNonMockDept) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "empty_remote_departments");
        }
        boolean hasActiveFeishuUser = nonDeletedUsers.stream()
                .anyMatch(
                        u -> u.getAuthProvider() == AuthProvider.FEISHU
                                && u.getStatus() == UserStatus.ACTIVE);
        if (merged.active().isEmpty() && merged.inactive().isEmpty() && hasActiveFeishuUser) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "empty_remote_employees");
        }
    }

    private Map<String, DepartmentEntity> upsertFeishuDepartments(
            List<RemoteDepartment> ordered, List<DepartmentEntity> existing, Instant now) {
        Map<String, DepartmentEntity> existingById = new HashMap<>();
        for (DepartmentEntity department : existing) {
            existingById.put(department.getExternalId(), department);
        }
        Map<String, DepartmentEntity> synced = new HashMap<>();
        for (RemoteDepartment remote : ordered) {
            DepartmentEntity department = existingById.get(remote.externalId());
            boolean isNew = department == null;
            if (isNew) {
                department = new DepartmentEntity();
                department.setId(Ids.newId("dept"));
                department.setExternalId(remote.externalId());
                department.setCreatedAt(now);
            }
            // 部门按父先于子的顺序处理，父部门的本地路径已确定。
            DepartmentEntity parent = synced.get(remote.parentExternalId());
            String path = (parent == null ? "/" : parent.getPath()) + department.getId() + "/";
            if (path.length() > MAX_DEPARTMENT_PATH_LENGTH) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "department_path_too_long");
            }
            department.setParentId(parent == null ? null : parent.getId());
            department.setPath(path);
            department.setName(remote.name());
            department.setSortOrder(remote.orderIndex());
            department.setStatus(DepartmentStatus.ACTIVE);
            department.setLastSyncedAt(now);
            department.setUpdatedAt(now);
            if (isNew) {
                departmentMapper.insert(department);
            } else {
                departmentMapper.updateById(department);
            }
            synced.put(remote.externalId(), department);
        }
        return synced;
    }

    private int archiveMissingDepartments(
            List<DepartmentEntity> existing, Set<String> syncedExternalIds, Instant now) {
        int archived = 0;
        for (DepartmentEntity department : existing) {
            String externalId = department.getExternalId();
            if (!syncedExternalIds.contains(externalId)
                    && (externalId == null || !externalId.startsWith(MOCK_DEPT_EXTERNAL_PREFIX))
                    && department.getStatus() != DepartmentStatus.ARCHIVED) {
                department.setStatus(DepartmentStatus.ARCHIVED);
                department.setUpdatedAt(now);
                departmentMapper.updateById(department);
                archived++;
            }
        }
        return archived;
    }

    private EmployeeSyncResult syncFeishuEmployees(
            MergedEmployees employees,
            List<UserEntity> existingUsers,
            Map<String, DepartmentEntity> departments,
            Instant now) {
        Map<String, UserEntity> byUnionId = new HashMap<>();
        Map<String, UserEntity> byOpenId = new HashMap<>();
        Map<String, String> emailOwners = new HashMap<>();
        Map<String, UserEntity> departed = new LinkedHashMap<>();
        for (UserEntity user : existingUsers) {
            indexFeishuIds(user, byUnionId, byOpenId);
            if (user.getEmail() != null) {
                emailOwners.put(user.getEmail(), user.getId());
            }
            if (user.getAuthProvider() == AuthProvider.FEISHU
                    && user.getStatus() == UserStatus.ACTIVE) {
                departed.put(user.getId(), user);
            }
        }

        Set<String> activeIds = new HashSet<>();
        int upserted = 0;
        for (RemoteEmployee employee : employees.active()) {
            UserEntity matched = matchEmployee(employee, byUnionId, byOpenId);
            if (matched != null && matched.getAuthProvider() != AuthProvider.FEISHU) {
                continue;
            }
            UserEntity user = upsertFeishuEmployee(employee, matched, emailOwners, now);
            indexFeishuIds(user, byUnionId, byOpenId);
            replaceEmployeeDepartments(user.getId(), employee.departmentExternalIds(), departments);
            activeIds.add(user.getId());
            departed.remove(user.getId());
            upserted++;
        }

        for (RemoteEmployee employee : employees.inactive()) {
            UserEntity user = matchEmployee(employee, byUnionId, byOpenId);
            if (user != null
                    && user.getAuthProvider() == AuthProvider.FEISHU
                    && !activeIds.contains(user.getId())) {
                departed.put(user.getId(), user);
            }
        }
        int disabled = 0;
        int sessionsRevoked = 0;
        for (UserEntity user : departed.values()) {
            if (user.getStatus() != UserStatus.DISABLED) {
                user.setStatus(UserStatus.DISABLED);
                user.setLastSyncedAt(now);
                user.setUpdatedAt(now);
                userMapper.updateById(user);
                disabled++;
            }
            sessionsRevoked += authSessionPort.revokeAllByUserId(user.getId(), now);
        }
        return new EmployeeSyncResult(upserted, disabled, sessionsRevoked);
    }

    private static void indexFeishuIds(
            UserEntity user, Map<String, UserEntity> byUnionId, Map<String, UserEntity> byOpenId) {
        if (user.getExternalUnionId() != null) {
            byUnionId.put(user.getExternalUnionId(), user);
        }
        if (user.getExternalOpenId() != null) {
            byOpenId.put(user.getExternalOpenId(), user);
        }
    }

    private UserEntity upsertFeishuEmployee(
            RemoteEmployee employee,
            UserEntity matched,
            Map<String, String> emailOwners,
            Instant now) {
        UserEntity user = matched;
        if (user == null) {
            user = new UserEntity();
            user.setId(Ids.newId("usr"));
            user.setRole(UserRole.MEMBER);
            user.setAuthProvider(AuthProvider.FEISHU);
            user.setCreatedAt(now);
        }
        if (employee.unionId() != null) {
            user.setExternalUnionId(employee.unionId());
        }
        if (employee.openId() != null) {
            user.setExternalOpenId(employee.openId());
        }
        if (employee.name() != null) {
            user.setDisplayName(employee.name());
        }
        applyUniqueEmail(user, employee.email(), emailOwners);
        user.setEmployeeNo(employee.employeeNo());
        user.setAvatarUrl(employee.avatarUrl());
        user.setJobTitle(employee.jobTitle());
        user.setStatus(UserStatus.ACTIVE);
        user.setLastSyncedAt(now);
        user.setUpdatedAt(now);
        if (matched == null) {
            userMapper.insert(user);
        } else {
            userMapper.updateById(user);
        }
        return user;
    }

    private static void applyUniqueEmail(
            UserEntity user, String rawEmail, Map<String, String> emailOwners) {
        String email = normalizeOptionalEmail(rawEmail);
        if (email == null) {
            return;
        }
        String owner = emailOwners.get(email);
        if (owner == null || owner.equals(user.getId())) {
            emailOwners.remove(user.getEmail());
            user.setEmail(email);
            emailOwners.put(email, user.getId());
        }
    }

    @SuppressWarnings("null")
    private void replaceEmployeeDepartments(
            String userId, List<String> externalIds, Map<String, DepartmentEntity> departments) {
        userDepartmentMapper.delete(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .eq(UserDepartmentEntity::getUserId, userId));
        if (externalIds == null) {
            return;
        }
        Set<String> assigned = new LinkedHashSet<>();
        for (String externalId : externalIds) {
            DepartmentEntity department = departments.get(externalId);
            if (department != null && assigned.add(department.getId())) {
                UserDepartmentEntity membership = new UserDepartmentEntity();
                membership.setUserId(userId);
                membership.setDepartmentId(department.getId());
                membership.setPrimaryDepartment(assigned.size() == 1);
                userDepartmentMapper.insert(membership);
            }
        }
    }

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
                reconcilePriorOpenKey(merged, key, emp.openId());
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

    private static void reconcilePriorOpenKey(
            Map<String, RemoteEmployee> merged, String unionKey, String openId) {
        String priorOpenKey = "o:" + openId;
        if (!merged.containsKey(priorOpenKey) || unionKey.equals(priorOpenKey)) {
            return;
        }
        RemoteEmployee prior = merged.remove(priorOpenKey);
        RemoteEmployee existingByUnion = merged.get(unionKey);
        merged.put(
                unionKey,
                existingByUnion == null ? prior : combineEmployees(existingByUnion, prior));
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
