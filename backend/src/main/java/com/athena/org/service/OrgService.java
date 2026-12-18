package com.athena.org.service;

import com.athena.access.service.AccessPolicyService;
import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.org.client.FeishuClient;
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
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.org.model.OrgModels.UserDepartmentItem;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthSessionPort;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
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
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 超级管理员专属组织树管理、用户角色分权、启停吊销与飞书通讯录同步应用服务。
 */
@Service
public class OrgService {

    private static final Logger log = LoggerFactory.getLogger(OrgService.class);

    public static final int MAX_DEPARTMENT_DEPTH = 64;
    static final int MAX_DEPARTMENT_PATH_LENGTH = 2048;
    static final int FEISHU_FETCH_CONCURRENCY = 4;
    static final int FEISHU_FETCH_QUEUE_CAPACITY = 64;
    private static final long FEISHU_SYNC_ADVISORY_LOCK_KEY = 0x415448454E414653L;
    private static final int FEISHU_FETCH_KEEP_ALIVE_SECONDS = 30;
    private static final int WRITE_BATCH_SIZE = 200;
    private static final String MOCK_DEPT_EXTERNAL_PREFIX = "mock_dept_";

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final AuthSessionPort authSessionPort;
    private final FeishuClient feishuClient;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final AccessPolicyService accessPolicyService;
    private final ThreadPoolExecutor feishuFetchExecutor;
    private final AtomicBoolean feishuSyncInFlight = new AtomicBoolean(false);

    private record OrgRelations(
            Map<String, List<UserDepartmentItem>> departments,
            Map<String, List<DeptAdminScopeResponse>> scopes) {
    }

    private record MergedEmployees(List<RemoteEmployee> active, List<RemoteEmployee> inactive) {
    }

    private record EmployeeSyncResult(int upserted, int disabled, int sessionsRevoked) {
    }

    public OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionPort authSessionPort,
            FeishuClient feishuClient,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                authSessionPort,
                feishuClient,
                transactionTemplate,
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
            FeishuClient feishuClient,
            TransactionTemplate transactionTemplate,
            Clock clock,
            AccessPolicyService accessPolicyService) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.authSessionPort = authSessionPort;
        this.feishuClient = feishuClient;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.accessPolicyService = accessPolicyService;
        this.feishuFetchExecutor = createFeishuFetchExecutor();
    }

    private static ThreadPoolExecutor createFeishuFetchExecutor() {
        AtomicInteger threadNumber = new AtomicInteger();
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(
                        FEISHU_FETCH_CONCURRENCY,
                        FEISHU_FETCH_CONCURRENCY,
                        FEISHU_FETCH_KEEP_ALIVE_SECONDS,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(FEISHU_FETCH_QUEUE_CAPACITY),
                        runnable -> {
                            Thread thread = new Thread(
                                    runnable,
                                    "feishu-org-fetch-" + threadNumber.incrementAndGet());
                            thread.setDaemon(true);
                            return thread;
                        });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    @PreDestroy
    public void shutdownFeishuFetchExecutor() {
        feishuFetchExecutor.shutdownNow();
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
                                row.getLastSyncedAt(),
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
     * 手动触发飞书通讯录组织树与员工同步；未启用飞书时返回 409 feishu_not_enabled。
     */
    public FeishuSyncResponse syncFromFeishu(AuthContext actor) {
        requireActiveSuperAdmin(actor);
        return syncDirectory(() -> requireActiveSuperAdmin(actor));
    }

    /**
     * 离线运维 CLI 专用：绕过 HTTP 会话校验，以系统级身份执行飞书通讯录组织树原子同步。
     */
    public FeishuSyncResponse syncFromFeishuSystem() {
        return syncDirectory(null);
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

    /**
     * 在内存中执行部门树去重、环路检测与深度校验，并按父先于子拓扑排序。
     */
    public static List<RemoteDepartment> validateAndOrderDepartments(
            List<RemoteDepartment> departments) {
        Map<String, RemoteDepartment> activeByExt = normalizeActiveDepartments(departments);
        Map<String, Integer> depths = computeDepartmentDepths(activeByExt);
        List<String> orderedIds = new ArrayList<>(activeByExt.keySet());
        orderedIds.sort(
                Comparator.comparingInt((String id) -> depths.get(id))
                        .thenComparingInt(id -> activeByExt.get(id).orderIndex())
                        .thenComparing(id -> id));
        return orderedIds.stream().map(activeByExt::get).toList();
    }

    private FeishuSyncResponse syncDirectory(Runnable preApplyGuard) {
        if (!feishuClient.isEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }
        if (!feishuSyncInFlight.compareAndSet(false, true)) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_sync_in_progress");
        }
        try {
            List<RemoteDepartment> departments =
                    validateAndOrderDepartments(feishuClient.listDepartments());
            Set<String> departmentIds = new LinkedHashSet<>();
            departmentIds.add("0");
            for (RemoteDepartment department : departments) {
                departmentIds.add(department.externalId());
            }
            List<RemoteEmployee> employees = fetchDepartmentEmployees(departmentIds);

            MergedEmployees merged = mergeRemoteEmployees(employees);
            return transactionTemplate.execute(
                    status -> applyFeishuDirectory(preApplyGuard, departments, merged));
        } finally {
            feishuSyncInFlight.set(false);
        }
    }

    private List<RemoteEmployee> fetchDepartmentEmployees(Collection<String> departmentIds) {
        List<String> ids = new ArrayList<>(departmentIds);
        if (ids.isEmpty()) {
            return List.of();
        }
        if (ids.size() == 1) {
            return feishuClient.listDepartmentUsers(ids.get(0));
        }
        Map<String, String> mdcContext = MDC.getCopyOfContextMap();
        ExecutorCompletionService<List<RemoteEmployee>> completion =
                new ExecutorCompletionService<>(feishuFetchExecutor);
        Map<Future<List<RemoteEmployee>>, Integer> inFlight = new LinkedHashMap<>();
        List<List<RemoteEmployee>> results = new ArrayList<>(Collections.nCopies(ids.size(), null));
        int nextIndex = 0;
        boolean completed = false;
        try {
            int window = Math.min(FEISHU_FETCH_CONCURRENCY, ids.size());
            while (nextIndex < window) {
                inFlight.put(
                        submitDepartmentUsersFetch(completion, ids.get(nextIndex), mdcContext),
                        nextIndex);
                nextIndex++;
            }
            while (!inFlight.isEmpty()) {
                Future<List<RemoteEmployee>> future = completion.take();
                Integer index = inFlight.remove(future);
                results.set(index, future.get());
                if (nextIndex < ids.size()) {
                    inFlight.put(
                            submitDepartmentUsersFetch(completion, ids.get(nextIndex), mdcContext),
                            nextIndex);
                    nextIndex++;
                }
            }
            List<RemoteEmployee> employees = new ArrayList<>();
            for (List<RemoteEmployee> batch : results) {
                employees.addAll(batch);
            }
            completed = true;
            return employees;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "feishu_sync_interrupted");
        } catch (ExecutionException e) {
            throw fetchFailureException(e.getCause());
        } finally {
            if (!completed) {
                for (Future<List<RemoteEmployee>> future : inFlight.keySet()) {
                    future.cancel(true);
                }
            }
        }
    }

    private Future<List<RemoteEmployee>> submitDepartmentUsersFetch(
            ExecutorCompletionService<List<RemoteEmployee>> completion,
            String departmentId,
            Map<String, String> mdcContext) {
        try {
            return completion.submit(() -> {
                applyMdcContext(mdcContext);
                try {
                    return feishuClient.listDepartmentUsers(departmentId);
                } finally {
                    MDC.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "feishu_sync_unavailable");
        }
    }

    private static void applyMdcContext(Map<String, String> mdcContext) {
        if (mdcContext == null || mdcContext.isEmpty()) {
            MDC.clear();
            return;
        }
        MDC.setContextMap(mdcContext);
    }

    private static DomainException fetchFailureException(Throwable cause) {
        if (cause instanceof DomainException domainException) {
            return domainException;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        log.warn(
                "feishu_department_users_fetch_failed type={}",
                cause != null ? cause.getClass().getSimpleName() : "null",
                cause);
        return new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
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
        Boolean locked = departmentMapper.tryAcquireAdvisoryXactLock(FEISHU_SYNC_ADVISORY_LOCK_KEY);
        if (Boolean.FALSE.equals(locked)) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_sync_in_progress");
        }
        Instant now = clock.instant();
        List<DepartmentEntity> existingDepartments = departmentMapper.selectList(null);
        List<UserEntity> nonDeletedUsers = userMapper.selectList(
                new LambdaQueryWrapper<UserEntity>().isNull(UserEntity::getDeletedAt));

        enforceEmptyDirectoryCircuitBreakers(
                orderedDepartments, merged, existingDepartments, nonDeletedUsers);

        Map<String, DepartmentEntity> syncedDepartments = prepareFeishuDepartments(
                orderedDepartments, existingDepartments, now);
        upsertDepartmentsBatch(new ArrayList<>(syncedDepartments.values()));
        int archived = archiveMissingDepartments(existingDepartments, syncedDepartments.keySet(), now);
        EmployeeSyncResult users = syncFeishuEmployees(merged, nonDeletedUsers, syncedDepartments, now);
        evictAllUserSnapshotsAfterCommit();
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

    private Map<String, DepartmentEntity> prepareFeishuDepartments(
            List<RemoteDepartment> ordered, List<DepartmentEntity> existing, Instant now) {
        Map<String, DepartmentEntity> existingById = new HashMap<>();
        for (DepartmentEntity department : existing) {
            existingById.put(department.getExternalId(), department);
        }
        Map<String, DepartmentEntity> synced = new LinkedHashMap<>();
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
            synced.put(remote.externalId(), department);
        }
        return synced;
    }

    private void upsertDepartmentsBatch(List<DepartmentEntity> departments) {
        for (int start = 0; start < departments.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, departments.size());
            departmentMapper.upsertBatch(departments.subList(start, end));
        }
    }

    @SuppressWarnings("null")
    private int archiveMissingDepartments(
            List<DepartmentEntity> existing, Set<String> syncedExternalIds, Instant now) {
        List<String> toArchiveIds = new ArrayList<>();
        for (DepartmentEntity department : existing) {
            String externalId = department.getExternalId();
            if (!syncedExternalIds.contains(externalId)
                    && (externalId == null || !externalId.startsWith(MOCK_DEPT_EXTERNAL_PREFIX))
                    && department.getStatus() != DepartmentStatus.ARCHIVED) {
                department.setStatus(DepartmentStatus.ARCHIVED);
                department.setUpdatedAt(now);
                toArchiveIds.add(department.getId());
            }
        }
        for (int start = 0; start < toArchiveIds.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, toArchiveIds.size());
            departmentMapper.update(
                    null,
                    new LambdaUpdateWrapper<DepartmentEntity>()
                            .set(DepartmentEntity::getStatus, DepartmentStatus.ARCHIVED)
                            .set(DepartmentEntity::getUpdatedAt, now)
                            .in(DepartmentEntity::getId, toArchiveIds.subList(start, end)));
        }
        return toArchiveIds.size();
    }

    @SuppressWarnings("null")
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
        Map<String, List<UserDepartmentEntity>> membershipsByUserId = new LinkedHashMap<>();
        Map<String, UserEntity> upsertedUsers = new LinkedHashMap<>();
        int upserted = 0;
        for (RemoteEmployee employee : employees.active()) {
            UserEntity matched = matchEmployee(employee, byUnionId, byOpenId);
            if (matched != null && matched.getAuthProvider() != AuthProvider.FEISHU) {
                continue;
            }
            UserEntity user = prepareFeishuEmployee(employee, matched, emailOwners, now);
            upsertedUsers.put(user.getId(), user);
            indexFeishuIds(user, byUnionId, byOpenId);
            List<UserDepartmentEntity> userMemberships = new ArrayList<>();
            collectEmployeeMemberships(
                    user.getId(), employee.departmentExternalIds(), departments, userMemberships);
            membershipsByUserId.put(user.getId(), userMemberships);
            activeIds.add(user.getId());
            departed.remove(user.getId());
            upserted++;
        }
        upsertUsersBatch(new ArrayList<>(upsertedUsers.values()));
        replaceEmployeeDepartmentsBatch(membershipsByUserId);

        for (RemoteEmployee employee : employees.inactive()) {
            UserEntity user = matchEmployee(employee, byUnionId, byOpenId);
            if (user != null
                    && user.getAuthProvider() == AuthProvider.FEISHU
                    && !activeIds.contains(user.getId())) {
                departed.put(user.getId(), user);
            }
        }
        List<String> toDisableIds = new ArrayList<>();
        for (UserEntity user : departed.values()) {
            if (user.getStatus() != UserStatus.DISABLED) {
                user.setStatus(UserStatus.DISABLED);
                user.setLastSyncedAt(now);
                user.setUpdatedAt(now);
                toDisableIds.add(user.getId());
            }
        }
        for (int start = 0; start < toDisableIds.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, toDisableIds.size());
            userMapper.update(
                    null,
                    new LambdaUpdateWrapper<UserEntity>()
                            .set(UserEntity::getStatus, UserStatus.DISABLED)
                            .set(UserEntity::getLastSyncedAt, now)
                            .set(UserEntity::getUpdatedAt, now)
                            .in(UserEntity::getId, toDisableIds.subList(start, end)));
        }
        int sessionsRevoked = revokeDepartedSessions(departed.keySet(), now);
        return new EmployeeSyncResult(upserted, toDisableIds.size(), sessionsRevoked);
    }

    private void upsertUsersBatch(List<UserEntity> users) {
        for (int start = 0; start < users.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, users.size());
            userMapper.upsertBatch(users.subList(start, end));
        }
    }

    private int revokeDepartedSessions(Collection<String> departedUserIds, Instant now) {
        List<String> userIds = new ArrayList<>(departedUserIds);
        int sessionsRevoked = 0;
        for (int start = 0; start < userIds.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, userIds.size());
            sessionsRevoked +=
                    authSessionPort.revokeAllByUserIds(userIds.subList(start, end), now);
        }
        return sessionsRevoked;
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

    private UserEntity prepareFeishuEmployee(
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
        return user;
    }

    private static void applyUniqueEmail(
            UserEntity user, String rawEmail, Map<String, String> emailOwners) {
        String email = CommonUtils.normalizeOptionalEmail(rawEmail);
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

    private static void collectEmployeeMemberships(
            String userId,
            List<String> externalIds,
            Map<String, DepartmentEntity> departments,
            List<UserDepartmentEntity> out) {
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
                out.add(membership);
            }
        }
    }

    @SuppressWarnings("null")
    private void replaceEmployeeDepartmentsBatch(
            Map<String, List<UserDepartmentEntity>> membershipsByUserId) {
        if (membershipsByUserId.isEmpty()) {
            return;
        }
        List<String> syncedUserIds = new ArrayList<>(membershipsByUserId.keySet());
        Map<UserDepartmentMapper.UserDepartmentPair, Boolean> existingMap = new HashMap<>();
        for (int start = 0; start < syncedUserIds.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, syncedUserIds.size());
            List<UserDepartmentEntity> existingRows = userDepartmentMapper.selectList(
                    new LambdaQueryWrapper<UserDepartmentEntity>()
                            .in(UserDepartmentEntity::getUserId, syncedUserIds.subList(start, end)));
            for (UserDepartmentEntity row : existingRows) {
                existingMap.put(
                        new UserDepartmentMapper.UserDepartmentPair(
                                row.getUserId(), row.getDepartmentId()),
                        Boolean.TRUE.equals(row.getPrimaryDepartment()));
            }
        }

        Map<UserDepartmentMapper.UserDepartmentPair, UserDepartmentEntity> desiredMap =
                new LinkedHashMap<>();
        for (List<UserDepartmentEntity> userMemberships : membershipsByUserId.values()) {
            for (UserDepartmentEntity row : userMemberships) {
                desiredMap.put(
                        new UserDepartmentMapper.UserDepartmentPair(
                                row.getUserId(), row.getDepartmentId()),
                        row);
            }
        }

        List<UserDepartmentMapper.UserDepartmentPair> toDelete = new ArrayList<>();
        for (Map.Entry<UserDepartmentMapper.UserDepartmentPair, Boolean> entry :
                existingMap.entrySet()) {
            UserDepartmentEntity desired = desiredMap.get(entry.getKey());
            if (desired == null
                    || !entry.getValue().equals(Boolean.TRUE.equals(desired.getPrimaryDepartment()))) {
                toDelete.add(entry.getKey());
            }
        }

        List<UserDepartmentEntity> toInsert = new ArrayList<>();
        for (Map.Entry<UserDepartmentMapper.UserDepartmentPair, UserDepartmentEntity> entry :
                desiredMap.entrySet()) {
            Boolean existingPrimary = existingMap.get(entry.getKey());
            if (existingPrimary == null
                    || !existingPrimary.equals(
                            Boolean.TRUE.equals(entry.getValue().getPrimaryDepartment()))) {
                toInsert.add(entry.getValue());
            }
        }

        for (int start = 0; start < toDelete.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, toDelete.size());
            userDepartmentMapper.deletePairsBatch(toDelete.subList(start, end));
        }
        for (int start = 0; start < toInsert.size(); start += WRITE_BATCH_SIZE) {
            int end = Math.min(start + WRITE_BATCH_SIZE, toInsert.size());
            userDepartmentMapper.insertBatch(toInsert.subList(start, end));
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
        Set<String> combinedDepts = new LinkedHashSet<>();
        if (base.departmentExternalIds() != null) {
            combinedDepts.addAll(base.departmentExternalIds());
        }
        if (incoming.departmentExternalIds() != null) {
            combinedDepts.addAll(incoming.departmentExternalIds());
        }
        return new RemoteEmployee(
                firstNonNull(base.unionId(), incoming.unionId()),
                firstNonNull(base.openId(), incoming.openId()),
                firstNonNull(base.name(), incoming.name()),
                firstNonNull(base.email(), incoming.email()),
                firstNonNull(base.employeeNo(), incoming.employeeNo()),
                firstNonNull(base.avatarUrl(), incoming.avatarUrl()),
                firstNonNull(base.jobTitle(), incoming.jobTitle()),
                new ArrayList<>(combinedDepts),
                base.isActive() && incoming.isActive());
    }

    private static <T> T firstNonNull(T first, T second) {
        return first != null ? first : second;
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
        if (accessPolicyService == null) {
            return;
        }
        accessPolicyService.evictUserSnapshotAfterCommit(userId);
    }

    private void evictAllUserSnapshotsAfterCommit() {
        if (accessPolicyService == null) {
            return;
        }
        accessPolicyService.evictAllUserSnapshotsAfterCommit();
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
