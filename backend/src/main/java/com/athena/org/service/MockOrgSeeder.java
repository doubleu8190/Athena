package com.athena.org.service;

import com.athena.config.AthenaProperties;
import com.athena.security.enums.UserRole;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.security.enums.AuthProvider;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;

/**
 * 非生产本地 Mock 组织树（5 部门）、6 个平台测试账号与 18 个场景角色测试账号（10 招聘 + 8 薪酬）的幂等启动预置器。
 */
@Component
public class MockOrgSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(MockOrgSeeder.class);

    public static final String MOCK_DEPT_ROOT_ID = "dept_mock_root";
    public static final String MOCK_DEPT_RD_ID = "dept_mock_rd";
    public static final String MOCK_DEPT_PLATFORM_ID = "dept_mock_platform";
    public static final String MOCK_DEPT_FIN_ID = "dept_mock_fin";
    public static final String MOCK_DEPT_HR_ID = "dept_mock_hr";

    private record DeptSeed(
            String id, String externalId, String parentId, String name, String path, int orderIndex) {
    }

    private record UserSeed(
            String id,
            String displayName,
            String email,
            UserRole role,
            String employeeNo,
            String jobTitle,
            String deptId) {
    }

    private record ScopeSeed(String userId, String deptId, boolean includeSub) {
    }

    private static final List<DeptSeed> MOCK_DEPARTMENTS = List.of(
            new DeptSeed(MOCK_DEPT_ROOT_ID, "mock_dept_root", null, "集团总部", "/" + MOCK_DEPT_ROOT_ID + "/", 1),
            new DeptSeed(MOCK_DEPT_RD_ID, "mock_dept_rd", MOCK_DEPT_ROOT_ID, "研发部",
                    "/" + MOCK_DEPT_ROOT_ID + "/" + MOCK_DEPT_RD_ID + "/", 10),
            new DeptSeed(MOCK_DEPT_PLATFORM_ID, "mock_dept_platform", MOCK_DEPT_RD_ID, "平台架构组",
                    "/" + MOCK_DEPT_ROOT_ID + "/" + MOCK_DEPT_RD_ID + "/" + MOCK_DEPT_PLATFORM_ID + "/", 11),
            new DeptSeed(MOCK_DEPT_FIN_ID, "mock_dept_fin", MOCK_DEPT_ROOT_ID, "财务部",
                    "/" + MOCK_DEPT_ROOT_ID + "/" + MOCK_DEPT_FIN_ID + "/", 20),
            new DeptSeed(MOCK_DEPT_HR_ID, "mock_dept_hr", MOCK_DEPT_ROOT_ID, "人力资源部",
                    "/" + MOCK_DEPT_ROOT_ID + "/" + MOCK_DEPT_HR_ID + "/", 30));

    private static final List<UserSeed> MOCK_USERS = List.of(
            new UserSeed("mock_super_admin", "系统超管", "mock_super_admin@mock.athena.local", UserRole.SUPER_ADMIN,
                    "MOCK001", "系统超级管理员", MOCK_DEPT_ROOT_ID),
            new UserSeed("mock_fin_admin", "财务主管", "mock_fin_admin@mock.athena.local", UserRole.DEPT_ADMIN, "MOCK002",
                    "财务部负责人", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_rd_admin", "研发主管", "mock_rd_admin@mock.athena.local", UserRole.DEPT_ADMIN, "MOCK003",
                    "研发部负责人", MOCK_DEPT_RD_ID),
            new UserSeed("mock_fin_member", "财务员工", "mock_fin_member@mock.athena.local", UserRole.MEMBER, "MOCK004",
                    "高级财务专员", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_rd_member", "研发员工", "mock_rd_member@mock.athena.local", UserRole.MEMBER, "MOCK005",
                    "平台架构师", MOCK_DEPT_PLATFORM_ID),
            new UserSeed("mock_hr_member", "人事员工", "mock_hr_member@mock.athena.local", UserRole.MEMBER, "MOCK006",
                    "人力资源专员", MOCK_DEPT_HR_ID),
            // 当前已实现场景相关的角色测试账号：employee_no 与 MCP 的 operator_id 保持一致。
            new UserSeed("mock_recruit_recruiter", "招聘专员", "u9001@mock.athena.local", UserRole.MEMBER, "U9001",
                    "招聘系统角色 · HR_RECRUITER", MOCK_DEPT_HR_ID),
            new UserSeed("mock_recruit_hr_lead", "招聘负责人", "u9002@mock.athena.local", UserRole.MEMBER, "U9002",
                    "招聘系统角色 · HR_LEAD", MOCK_DEPT_HR_ID),
            new UserSeed("mock_recruit_hrd", "人力资源总监", "u9003@mock.athena.local", UserRole.MEMBER, "U9003",
                    "招聘系统角色 · HRD", MOCK_DEPT_HR_ID),
            new UserSeed("mock_recruit_hm", "用人主管", "u9004@mock.athena.local", UserRole.MEMBER, "U9004",
                    "招聘系统角色 · HIRING_MANAGER", MOCK_DEPT_PLATFORM_ID),
            new UserSeed("mock_recruit_interviewer", "技术面试官", "u9005@mock.athena.local", UserRole.MEMBER, "U9005",
                    "招聘系统角色 · INTERVIEWER", MOCK_DEPT_PLATFORM_ID),
            new UserSeed("mock_recruit_dept_vp", "部门VP", "u9006@mock.athena.local", UserRole.MEMBER, "U9006",
                    "招聘系统角色 · DEPT_VP", MOCK_DEPT_RD_ID),
            new UserSeed("mock_recruit_cfo", "财务负责人", "u9009@mock.athena.local", UserRole.MEMBER, "U9009",
                    "招聘系统角色 · CFO", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_recruit_vendor_ops", "供应商运营", "u9010@mock.athena.local", UserRole.MEMBER, "U9010",
                    "招聘系统角色 · VENDOR_OPS", MOCK_DEPT_HR_ID),
            new UserSeed("mock_recruit_campus_ops", "校招运营", "u9011@mock.athena.local", UserRole.MEMBER, "U9011",
                    "招聘系统角色 · CAMPUS_OPS", MOCK_DEPT_HR_ID),
            new UserSeed("mock_recruit_analyst", "招聘数据分析师", "u9012@mock.athena.local", UserRole.MEMBER, "U9012",
                    "招聘系统角色 · ANALYST", MOCK_DEPT_HR_ID),
            new UserSeed("mock_payroll_auditor", "薪酬审计主管", "p9001@mock.athena.local", UserRole.MEMBER, "P9001",
                    "薪酬系统角色 · PAYROLL_AUDITOR", MOCK_DEPT_HR_ID),
            new UserSeed("mock_payroll_specialist_ec", "华东薪酬专员", "p9002@mock.athena.local", UserRole.MEMBER, "P9002",
                    "薪酬系统角色 · PAYROLL_SPECIALIST", MOCK_DEPT_HR_ID),
            new UserSeed("mock_payroll_finance_reviewer", "财务复核经理", "p9003@mock.athena.local", UserRole.MEMBER, "P9003",
                    "薪酬系统角色 · FINANCE_REVIEWER", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_payroll_internal_auditor", "内审合规专家", "p9004@mock.athena.local", UserRole.MEMBER, "P9004",
                    "薪酬系统角色 · INTERNAL_AUDITOR", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_payroll_hrbp", "薪酬分析HRBP", "p9005@mock.athena.local", UserRole.MEMBER, "P9005",
                    "薪酬系统角色 · HRBP", MOCK_DEPT_HR_ID),
            new UserSeed("mock_payroll_specialist_hq", "总部薪酬专员", "p9007@mock.athena.local", UserRole.MEMBER, "P9007",
                    "薪酬系统角色 · PAYROLL_SPECIALIST", MOCK_DEPT_HR_ID),
            new UserSeed("mock_payroll_cfo", "首席财务官(薪酬)", "p9008@mock.athena.local", UserRole.MEMBER, "P9008",
                    "薪酬系统角色 · CFO", MOCK_DEPT_FIN_ID),
            new UserSeed("mock_payroll_hrd", "人力资源总监(薪酬)", "p9009@mock.athena.local", UserRole.MEMBER, "P9009",
                    "薪酬系统角色 · HRD", MOCK_DEPT_HR_ID));

    private static final List<ScopeSeed> MOCK_SCOPES = List.of(
            new ScopeSeed("mock_fin_admin", MOCK_DEPT_FIN_ID, true),
            new ScopeSeed("mock_rd_admin", MOCK_DEPT_RD_ID, true));

    private final AthenaProperties properties;
    private final DepartmentMapper departmentMapper;
    private final UserMapper userMapper;
    private final UserDepartmentMapper userDepartmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;

    public MockOrgSeeder(
            AthenaProperties properties,
            DepartmentMapper departmentMapper,
            UserMapper userMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper) {
        this.properties = properties;
        this.departmentMapper = departmentMapper;
        this.userMapper = userMapper;
        this.userDepartmentMapper = userDepartmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments args) {
        if (properties.isProduction() || !properties.isAuthMockEnabled()) {
            return;
        }
        seed();
    }

    /**
     * 幂等预置 5 个 Mock 部门与 24 个 Mock 账号，不覆盖已有自定义变更。
     */
    @Transactional(rollbackFor = Exception.class)
    public void seed() {
        Instant now = Instant.now();
        seedDepartments(now);
        Set<String> newlyCreatedUserIds = seedUsers(now);
        seedUserDepartments(newlyCreatedUserIds);
        seedDeptAdminScopes(newlyCreatedUserIds, now);
        log.info("mock_org_seed_completed newly_created_users={}", newlyCreatedUserIds.size());
    }

    @SuppressWarnings("null")
    private void seedDepartments(Instant now) {
        for (DeptSeed seed : MOCK_DEPARTMENTS) {
            if (departmentMapper.selectById(seed.id()) != null) {
                continue;
            }
            DepartmentEntity byExt = departmentMapper.selectOne(
                    new LambdaQueryWrapper<DepartmentEntity>()
                            .eq(DepartmentEntity::getExternalId, seed.externalId()));
            if (byExt != null) {
                continue;
            }
            DepartmentEntity dept = new DepartmentEntity();
            dept.setId(seed.id());
            dept.setExternalId(seed.externalId());
            dept.setParentId(seed.parentId());
            dept.setName(seed.name());
            dept.setPath(seed.path());
            dept.setSortOrder(seed.orderIndex());
            dept.setStatus(DepartmentStatus.ACTIVE);
            dept.setCreatedAt(now);
            dept.setUpdatedAt(now);
            departmentMapper.insert(dept);
        }
    }

    @SuppressWarnings("null")
    private Set<String> seedUsers(Instant now) {
        Set<String> newlyCreatedUserIds = new HashSet<>();
        for (UserSeed seed : MOCK_USERS) {
            if (userMapper.selectById(seed.id()) != null) {
                continue;
            }
            if (userMapper.selectOne(
                    new LambdaQueryWrapper<UserEntity>()
                            .eq(UserEntity::getEmail, seed.email())
                            .isNull(UserEntity::getDeletedAt)) != null) {
                continue;
            }
            UserEntity user = new UserEntity();
            user.setId(seed.id());
            user.setEmail(seed.email());
            user.setDisplayName(seed.displayName());
            user.setStatus(UserStatus.ACTIVE);
            user.setRole(seed.role());
            user.setAuthProvider(AuthProvider.MOCK);
            user.setEmployeeNo(seed.employeeNo());
            user.setJobTitle(seed.jobTitle());
            user.setCreatedAt(now);
            user.setUpdatedAt(now);
            userMapper.insert(user);
            newlyCreatedUserIds.add(seed.id());
        }
        return newlyCreatedUserIds;
    }

    @SuppressWarnings("null")
    private void seedUserDepartments(Set<String> newlyCreatedUserIds) {
        for (UserSeed seed : MOCK_USERS) {
            if (!newlyCreatedUserIds.contains(seed.id())) {
                continue;
            }
            Long existingCount = userDepartmentMapper.selectCount(
                    new LambdaQueryWrapper<UserDepartmentEntity>()
                            .eq(UserDepartmentEntity::getUserId, seed.id())
                            .eq(UserDepartmentEntity::getDepartmentId, seed.deptId()));
            if (existingCount == null || existingCount == 0) {
                UserDepartmentEntity ud = new UserDepartmentEntity();
                ud.setUserId(seed.id());
                ud.setDepartmentId(seed.deptId());
                ud.setPrimaryDepartment(true);
                userDepartmentMapper.insert(ud);
            }
        }
    }

    @SuppressWarnings("null")
    private void seedDeptAdminScopes(Set<String> newlyCreatedUserIds, Instant now) {
        for (ScopeSeed scope : MOCK_SCOPES) {
            if (!newlyCreatedUserIds.contains(scope.userId())) {
                continue;
            }
            Long existingCount = deptAdminScopeMapper.selectCount(
                    new LambdaQueryWrapper<DeptAdminScopeEntity>()
                            .eq(DeptAdminScopeEntity::getUserId, scope.userId())
                            .eq(DeptAdminScopeEntity::getDepartmentId, scope.deptId()));
            if (existingCount == null || existingCount == 0) {
                DeptAdminScopeEntity entity = new DeptAdminScopeEntity();
                entity.setUserId(scope.userId());
                entity.setDepartmentId(scope.deptId());
                entity.setIncludeSubdepartments(scope.includeSub());
                entity.setCreatedAt(now);
                deptAdminScopeMapper.insert(entity);
            }
        }
    }
}
