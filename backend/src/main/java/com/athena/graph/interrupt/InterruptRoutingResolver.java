package com.athena.graph.interrupt;

import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class InterruptRoutingResolver {

    public static final String MODE_SESSION_OWNER = "SESSION_OWNER";
    public static final String MODE_INITIATOR_MANAGER = "INITIATOR_MANAGER";
    public static final String MODE_ROLE_GROUP = "ROLE_GROUP";
    public static final String MODE_EXPLICIT_USERS = "EXPLICIT_USERS";

    private final UserDepartmentMapper userDepartmentMapper;
    private final DepartmentMapper departmentMapper;
    private final DeptAdminScopeMapper deptAdminScopeMapper;
    private final Clock clock;

    @Autowired
    public InterruptRoutingResolver(
            @Nullable UserDepartmentMapper userDepartmentMapper,
            @Nullable DepartmentMapper departmentMapper,
            @Nullable DeptAdminScopeMapper deptAdminScopeMapper) {
        this(userDepartmentMapper, departmentMapper, deptAdminScopeMapper, Clock.systemUTC());
    }

    public InterruptRoutingResolver(
            UserDepartmentMapper userDepartmentMapper,
            DepartmentMapper departmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            Clock clock) {
        this.userDepartmentMapper = userDepartmentMapper;
        this.departmentMapper = departmentMapper;
        this.deptAdminScopeMapper = deptAdminScopeMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ResolvedInterruptRoute resolve(String initiatorId, InterruptSpec spec) {
        Map<String, Object> policy = spec == null || spec.routingPolicy() == null
                ? Map.of()
                : spec.routingPolicy();
        String mode = readString(policy, "mode", MODE_SESSION_OWNER).toUpperCase(Locale.ROOT);
        String approvalMode = "ALL".equalsIgnoreCase(readString(policy, "approval_mode", "ANY")) ? "ALL" : "ANY";
        String timeoutAction = normalizeTimeoutAction(readString(policy, "timeout_action", "EXPIRE"));
        Instant expiresAt = resolveExpiresAt(policy);
        @SuppressWarnings("unchecked")
        Map<String, Object> escalationPolicy = policy.get("escalation_policy") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : null;

        List<String> actors = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        List<String> requiredActors = new ArrayList<>();
        String summary = populateTargets(mode, approvalMode, initiatorId, spec, policy, actors, roles, requiredActors);

        if (actors.isEmpty() && roles.isEmpty()) {
            roles.add("SUPER_ADMIN");
            summary = "等待系统管理员审批";
        }

        return new ResolvedInterruptRoute(
                initiatorId,
                dedup(actors),
                dedup(roles),
                approvalMode,
                dedup(requiredActors),
                expiresAt,
                timeoutAction,
                escalationPolicy,
                summary);
    }

    private String populateTargets(
            String mode,
            String approvalMode,
            String initiatorId,
            InterruptSpec spec,
            Map<String, Object> policy,
            List<String> actors,
            List<String> roles,
            List<String> requiredActors) {
        return switch (mode) {
            case MODE_INITIATOR_MANAGER -> populateManagerTargets(initiatorId, actors, roles);
            case MODE_ROLE_GROUP -> populateRoleGroupTargets(policy, actors, roles);
            case MODE_EXPLICIT_USERS -> populateExplicitUserTargets(policy, approvalMode, actors, requiredActors);
            default -> populateDefaultTargets(initiatorId, spec, policy, actors, roles);
        };
    }

    private String populateManagerTargets(String initiatorId, List<String> actors, List<String> roles) {
        List<String> managers = findManagersForInitiator(initiatorId);
        if (!managers.isEmpty()) {
            actors.addAll(managers);
            return "等待部门审批人处理";
        }
        roles.add("SUPER_ADMIN");
        return "等待系统管理员审批";
    }

    private static String populateRoleGroupTargets(
            Map<String, Object> policy, List<String> actors, List<String> roles) {
        List<String> configuredRoles = readStringList(policy, "role_ids");
        roles.addAll(configuredRoles.isEmpty() ? List.of("SUPER_ADMIN") : configuredRoles);
        actors.addAll(readStringList(policy, "actor_ids"));
        return "等待指定审批组处理";
    }

    private static String populateExplicitUserTargets(
            Map<String, Object> policy,
            String approvalMode,
            List<String> actors,
            List<String> requiredActors) {
        List<String> explicit = readStringList(policy, "actor_ids");
        actors.addAll(explicit);
        if ("ALL".equals(approvalMode)) {
            requiredActors.addAll(explicit);
            return "等待全部指定审批人会签（共 " + explicit.size() + " 人）";
        }
        return explicit.isEmpty() ? "等待审批人处理" : "等待指定审批人处理";
    }

    private static String populateDefaultTargets(
            String initiatorId,
            InterruptSpec spec,
            Map<String, Object> policy,
            List<String> actors,
            List<String> roles) {
        List<String> configuredActors = readStringList(policy, "actor_ids");
        List<String> configuredRoles = readStringList(policy, "role_ids");
        if (!configuredActors.isEmpty() || !configuredRoles.isEmpty()) {
            actors.addAll(configuredActors);
            roles.addAll(configuredRoles);
            return "等待审批人处理";
        }
        if (initiatorId == null || initiatorId.isBlank()) {
            return "等待确认";
        }
        actors.add(initiatorId);
        if (spec != null && spec.type() == InterruptType.PLAN_REVIEW) {
            return "等待确认执行计划";
        }
        if (spec != null && spec.type() == InterruptType.USER_INPUT) {
            return "等待补充信息";
        }
        return "等待发起人确认";
    }

    public List<String> findManagersForInitiator(String initiatorId) {
        if (!canQueryManagers(initiatorId)) {
            return List.of();
        }
        List<UserDepartmentEntity> links = userDepartmentMapper.selectList(
                new LambdaQueryWrapper<UserDepartmentEntity>()
                        .eq(UserDepartmentEntity::getUserId, initiatorId));
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        Set<String> candidateManagers = new LinkedHashSet<>();
        for (UserDepartmentEntity link : links) {
            collectManagersAlongHierarchy(link.getDepartmentId(), initiatorId, candidateManagers);
        }
        return List.copyOf(candidateManagers);
    }

    private boolean canQueryManagers(String initiatorId) {
        return initiatorId != null
                && !initiatorId.isBlank()
                && userDepartmentMapper != null
                && departmentMapper != null
                && deptAdminScopeMapper != null;
    }

    private void collectManagersAlongHierarchy(
            String startDeptId, String initiatorId, Set<String> candidateManagers) {
        String deptId = startDeptId;
        for (int depth = 0; deptId != null && !deptId.isBlank() && depth < 16; depth++) {
            List<String> deptAdmins = findActiveDeptAdmins(deptId, initiatorId);
            if (!deptAdmins.isEmpty()) {
                candidateManagers.addAll(deptAdmins);
                return;
            }
            DepartmentEntity dept = departmentMapper.selectById(deptId);
            deptId = dept == null ? null : dept.getParentId();
        }
    }

    private List<String> findActiveDeptAdmins(String deptId, String initiatorId) {
        List<DeptAdminScopeEntity> scopes = deptAdminScopeMapper.selectList(
                new LambdaQueryWrapper<DeptAdminScopeEntity>()
                        .eq(DeptAdminScopeEntity::getDepartmentId, deptId));
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }
        List<String> admins = new ArrayList<>();
        for (DeptAdminScopeEntity scope : scopes) {
            String userId = scope.getUserId();
            if (userId != null && !userId.isBlank() && !userId.equals(initiatorId)) {
                admins.add(userId);
            }
        }
        return admins;
    }

    private Instant resolveExpiresAt(Map<String, Object> policy) {
        Object raw = policy.get("timeout_seconds");
        if (raw instanceof Number n && n.longValue() > 0L) {
            return clock.instant().plusSeconds(n.longValue());
        }
        return null;
    }

    private static String normalizeTimeoutAction(String raw) {
        if (raw == null) {
            return "EXPIRE";
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "REJECT" -> "REJECT";
            case "ESCALATE" -> "ESCALATE";
            default -> "EXPIRE";
        };
    }

    private static String readString(Map<String, Object> map, String key, String fallback) {
        Object val = map.get(key);
        if (val instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return fallback;
    }

    private static List<String> readStringList(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
            return out;
        }
        return List.of();
    }

    private static List<String> dedup(List<String> list) {
        return List.copyOf(new LinkedHashSet<>(list));
    }
}
