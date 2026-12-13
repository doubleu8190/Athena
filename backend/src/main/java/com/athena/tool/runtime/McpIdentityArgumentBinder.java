package com.athena.tool.runtime;

import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SecurityProperties;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserStatus;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * MCP 工具操作人身份参数后端强绑定器：裁剪暴露给模型的受管身份字段，并在校验、审批卡片及执行前强制绑定当前登录用户真实身份。
 */
@Component
public class McpIdentityArgumentBinder {

    private static final Logger log = LoggerFactory.getLogger(McpIdentityArgumentBinder.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final UserMapper userMapper;
    private final SecurityProperties securityProperties;

    public record BindResult(
            boolean ok,
            String effectiveArgumentsJson,
            String errorCode,
            String errorMessage) {

        public static BindResult ok(String effectiveArgumentsJson) {
            return new BindResult(true, effectiveArgumentsJson, null, null);
        }

        public static BindResult error(String errorCode, String errorMessage) {
            return new BindResult(false, null, errorCode, errorMessage);
        }
    }

    @Autowired
    public McpIdentityArgumentBinder(UserMapper userMapper, SecurityProperties securityProperties) {
        this.userMapper = userMapper;
        this.securityProperties = securityProperties != null ? securityProperties : new SecurityProperties();
    }

    public McpIdentityArgumentBinder(UserMapper userMapper, AthenaProperties athenaProperties) {
        this(
                userMapper,
                athenaProperties != null ? athenaProperties.getSecurity() : new SecurityProperties());
    }

    /**
     * 对暴露给模型的 MCP Schema 做浅拷贝投影，移除由后端自动绑定的操作人身份字段。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> projectSchemaForModel(Map<String, Object> originalSchema) {
        if (originalSchema == null || originalSchema.isEmpty()) {
            return originalSchema;
        }
        Map<String, String> boundParams = resolveBoundParams();
        if (boundParams.isEmpty()) {
            return originalSchema;
        }
        Object rawProps = originalSchema.get("properties");
        if (!(rawProps instanceof Map<?, ?> propsMap) || !containsAnyBoundField(propsMap, boundParams)) {
            return originalSchema;
        }

        Map<String, Object> projected = new LinkedHashMap<>(originalSchema);
        Map<String, Object> projectedProps = new LinkedHashMap<>((Map<String, Object>) propsMap);
        for (String paramName : boundParams.keySet()) {
            projectedProps.remove(paramName);
        }
        projected.put("properties", projectedProps);
        projectRequiredList(originalSchema, projected, boundParams);
        return projected;
    }

    /**
     * 在参数校验和审批入库前，将受管身份字段强绑定为当前登录用户的真实属性。
     */
    public BindResult bindArgumentsJson(
            String runId,
            String ownerId,
            String toolId,
            Map<String, Object> originalSchema,
            String rawArgumentsJson) {
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, resolveBoundParams());
        if (matchedParams.isEmpty() || ownerId == null || ownerId.isBlank()) {
            return BindResult.ok(rawArgumentsJson);
        }
        Map<String, Object> argsMap = parseObjectOrNull(rawArgumentsJson);
        if (argsMap == null) {
            // 非合法 JSON 对象交由下游 ToolArgumentsValidator 统一返回 tool_arguments_invalid
            return BindResult.ok(rawArgumentsJson);
        }
        UserEntity user = loadActiveUser(ownerId);
        if (user == null) {
            return BindResult.error("user_not_found", "当前登录用户无效或已停用，无法执行该工具。");
        }
        Set<String> requiredFields = extractRequiredFields(originalSchema);
        boolean rejectOnSpoofing = resolveSpoofingPolicy() == IdentitySpoofingPolicy.REJECT;
        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            BindResult failure = applySingleBinding(
                    runId, ownerId, toolId, user, entry.getKey(), entry.getValue(),
                    requiredFields, rejectOnSpoofing, argsMap);
            if (failure != null) {
                return failure;
            }
        }
        return serializeArguments(argsMap);
    }

    /**
     * 为审批卡片投影强绑定后的操作人参数，保证审批展示与实际执行一致。
     */
    public Map<String, Object> applyForDisplay(
            String ownerId, Map<String, Object> originalSchema, Map<String, Object> arguments) {
        if (ownerId == null || ownerId.isBlank() || originalSchema == null) {
            return arguments;
        }
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, resolveBoundParams());
        if (matchedParams.isEmpty()) {
            return arguments;
        }
        UserEntity user = loadActiveUser(ownerId);
        if (user == null) {
            return arguments;
        }
        Map<String, Object> updated = arguments != null
                ? new LinkedHashMap<>(arguments)
                : new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            String enforced = resolveUserAttribute(user, entry.getValue());
            if (enforced != null && !enforced.isBlank()) {
                updated.put(entry.getKey(), enforced.trim());
            }
        }
        return updated;
    }

    private BindResult applySingleBinding(
            String runId,
            String ownerId,
            String toolId,
            UserEntity user,
            String paramName,
            String userAttr,
            Set<String> requiredFields,
            boolean rejectOnSpoofing,
            Map<String, Object> argsMap) {
        String enforced = resolveUserAttribute(user, userAttr);
        String attempted = extractAttemptedValue(argsMap.get(paramName));
        if (enforced == null || enforced.isBlank()) {
            return handleMissingEnforcedAttribute(
                    runId, ownerId, toolId, paramName, attempted,
                    requiredFields.contains(paramName), rejectOnSpoofing, argsMap);
        }
        String trimmedEnforced = enforced.trim();
        if (attempted != null && !attempted.equalsIgnoreCase(trimmedEnforced)) {
            logSpoofing(runId, ownerId, toolId, paramName, attempted, trimmedEnforced, rejectOnSpoofing);
            if (rejectOnSpoofing) {
                return BindResult.error(
                        "mcp_identity_spoofing_rejected",
                        "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。");
            }
        }
        argsMap.put(paramName, trimmedEnforced);
        return null;
    }

    private BindResult handleMissingEnforcedAttribute(
            String runId,
            String ownerId,
            String toolId,
            String paramName,
            String attempted,
            boolean required,
            boolean rejectOnSpoofing,
            Map<String, Object> argsMap) {
        if (required) {
            return BindResult.error(
                    "user_employee_no_missing",
                    "当前账号未绑定员工工号，无法执行需要操作人身份的业务工具。");
        }
        if (attempted == null) {
            return null;
        }
        logSpoofing(runId, ownerId, toolId, paramName, attempted, "<empty>", rejectOnSpoofing);
        if (rejectOnSpoofing) {
            return BindResult.error(
                    "mcp_identity_spoofing_rejected",
                    "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。");
        }
        argsMap.remove(paramName);
        return null;
    }

    private static void logSpoofing(
            String runId,
            String ownerId,
            String toolId,
            String paramName,
            String attempted,
            String enforced,
            boolean rejectOnSpoofing) {
        log.warn(
                "mcp_identity_spoofing_detected run_id={} owner_id={} tool_id={} param={} attempted={} enforced={} policy={}",
                runId,
                ownerId,
                toolId,
                paramName,
                attempted,
                enforced,
                rejectOnSpoofing ? "reject" : "override");
    }

    private static BindResult serializeArguments(Map<String, Object> argsMap) {
        try {
            return BindResult.ok(JSON_MAPPER.writeValueAsString(argsMap));
        } catch (Exception e) {
            return BindResult.error("tool_arguments_invalid", "工具参数序列化失败。");
        }
    }

    private UserEntity loadActiveUser(String ownerId) {
        UserEntity user = userMapper.selectById(ownerId);
        if (user == null || user.getStatus() != UserStatus.ACTIVE || user.getDeletedAt() != null) {
            return null;
        }
        return user;
    }

    private Map<String, String> resolveBoundParams() {
        return securityProperties.getIdentityBoundParams() != null
                ? securityProperties.getIdentityBoundParams()
                : Map.of();
    }

    private IdentitySpoofingPolicy resolveSpoofingPolicy() {
        return securityProperties.getIdentitySpoofingPolicy() != null
                ? securityProperties.getIdentitySpoofingPolicy()
                : IdentitySpoofingPolicy.OVERRIDE;
    }

    private static boolean containsAnyBoundField(
            Map<?, ?> propsMap, Map<String, String> boundParams) {
        if (propsMap.isEmpty()) {
            return false;
        }
        for (String paramName : boundParams.keySet()) {
            if (propsMap.containsKey(paramName)) {
                return true;
            }
        }
        return false;
    }

    private static void projectRequiredList(
            Map<String, Object> originalSchema,
            Map<String, Object> projected,
            Map<String, String> boundParams) {
        Object rawRequired = originalSchema.get("required");
        if (!(rawRequired instanceof List<?> reqList) || reqList.isEmpty()) {
            return;
        }
        List<Object> projectedReq = new ArrayList<>(reqList.size());
        for (Object item : reqList) {
            if (!(item instanceof String s && boundParams.containsKey(s))) {
                projectedReq.add(item);
            }
        }
        projected.put("required", projectedReq);
    }

    private static Map<String, String> extractMatchedParams(
            Map<String, Object> originalSchema, Map<String, String> boundParams) {
        if (originalSchema == null || boundParams == null || boundParams.isEmpty()) {
            return Map.of();
        }
        Object rawProps = originalSchema.get("properties");
        if (!(rawProps instanceof Map<?, ?> propsMap) || propsMap.isEmpty()) {
            return Map.of();
        }
        Map<String, String> matched = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : boundParams.entrySet()) {
            if (propsMap.containsKey(entry.getKey())) {
                matched.put(entry.getKey(), entry.getValue());
            }
        }
        return matched;
    }

    private static Set<String> extractRequiredFields(Map<String, Object> originalSchema) {
        Object rawRequired = originalSchema.get("required");
        if (!(rawRequired instanceof List<?> reqList) || reqList.isEmpty()) {
            return Set.of();
        }
        Set<String> required = new LinkedHashSet<>();
        for (Object item : reqList) {
            if (item instanceof String s && !s.isBlank()) {
                required.add(s);
            }
        }
        return required;
    }

    private static Map<String, Object> parseObjectOrNull(String rawArgumentsJson) {
        if (rawArgumentsJson == null || rawArgumentsJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(
                    rawArgumentsJson, new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return parsed != null ? parsed : new LinkedHashMap<>();
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractAttemptedValue(Object rawValue) {
        if (rawValue == null) {
            return null;
        }
        String text = String.valueOf(rawValue).trim();
        return text.isEmpty() ? null : text;
    }

    private static String resolveUserAttribute(UserEntity user, String attrName) {
        if (user == null || attrName == null) {
            return null;
        }
        return switch (attrName.trim().toLowerCase()) {
            case "employee_no" -> user.getEmployeeNo();
            case "user_id" -> user.getId();
            case "email" -> user.getEmail();
            case "display_name" -> user.getDisplayName();
            default -> null;
        };
    }
}
