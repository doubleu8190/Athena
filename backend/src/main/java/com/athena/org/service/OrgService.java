package com.athena.org.service;

import com.athena.org.client.FeishuClient;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

    public static final int MAX_DEPARTMENT_DEPTH = FeishuDirectorySyncSupport.MAX_DEPARTMENT_DEPTH;
    public static final int MAX_DEPARTMENT_PATH_LENGTH = FeishuDirectorySyncSupport.MAX_DEPARTMENT_PATH_LENGTH;

    private final UserMapper userMapper;
    private final DepartmentMapper departmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final AuthSessionPort authSessionPort;
    private final OrgQuerySupport querySupport;
    private final FeishuDirectorySyncSupport syncSupport;
    private final Clock clock;

    @Autowired
    public OrgService(
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionPort authSessionPort,
            FeishuClient feishuClient,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.userMapper = userMapper;
        this.departmentMapper = departmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.authSessionPort = authSessionPort;
        this.querySupport = new OrgQuerySupport(
                userMapper, departmentMapper, userDepartmentMapper, deptAdminScopeMapper);
        this.syncSupport = new FeishuDirectorySyncSupport(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                authSessionPort,
                feishuClient,
                transactionTemplate,
                clock);
        this.clock = clock;
    }

    /**
     * 按物化路径与排序索引返回组织部门树列表（含各部门活跃人数）。
     */
    public DepartmentListResponse listDepartments(AuthContext actor, boolean includeArchived) {
        requireActiveSuperAdmin(actor);
        return querySupport.listDepartments(includeArchived);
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
        return querySupport.listUsers(
                departmentId, includeSubdepartments, roleFilter, statusFilter, query, page, pageSize);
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
        return querySupport.buildSingleUserResponse(target);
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

        return querySupport.buildSingleUserResponse(target);
    }

    /**
     * 手动触发飞书通讯录组织树与员工同步；未启用飞书时返回 409 feishu_not_enabled。
     */
    public FeishuSyncResponse syncFromFeishu(AuthContext actor) {
        requireActiveSuperAdmin(actor);
        return syncSupport.syncDirectory(() -> requireActiveSuperAdmin(actor));
    }

    /**
     * 离线运维 CLI 专用：绕过 HTTP 会话校验，以系统级身份执行飞书通讯录组织树原子同步。
     */
    public FeishuSyncResponse syncFromFeishuSystem() {
        return syncSupport.syncDirectory(null);
    }

    /**
     * 读取指定用户的活跃部门列表及已授权管辖部门 ID 列表（供 AuthService 拼装 /me 响应）。
     */
    public UserOrgMembership getUserOrgMembership(String userId) {
        return querySupport.getUserOrgMembership(userId);
    }

    /**
     * 读取全部活跃的非生产 Mock 账号及其部门、管辖范围。
     */
    public List<OrgUserResponse> listActiveMockUsers() {
        return querySupport.listActiveMockUsers();
    }

    /**
     * 在内存中执行部门树去重、环路检测与深度校验，并按父先于子拓扑排序。
     */
    public static List<RemoteDepartment> validateAndOrderDepartments(
            List<RemoteDepartment> departments) {
        return FeishuDirectorySyncSupport.validateAndOrderDepartments(departments);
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
        for (ManagedDepartmentInput scope : effectiveScopes) {
            DeptAdminScopeEntity entity = new DeptAdminScopeEntity();
            entity.setUserId(targetUserId);
            entity.setDepartmentId(scope.departmentId());
            entity.setIncludeSubdepartments(scope.includeSubdepartments());
            entity.setGrantedBy(grantedByUserId);
            entity.setCreatedAt(now);
            deptAdminScopeMapper.insert(entity);
        }
    }

    @SuppressWarnings("null")
    private void requireActiveSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        Instant now = clock.instant();
        if (!authSessionPort.isSessionActive(actor.user().id(), actor.sessionId(), now)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, actor.user().id())
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                        .isNull(UserEntity::getDeletedAt));
        if (user == null || user.getRole() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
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
