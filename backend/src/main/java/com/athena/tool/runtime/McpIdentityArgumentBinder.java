package com.athena.tool.runtime;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.SecurityProperties;
import com.athena.config.JacksonConfig;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final AthenaProperties athenaProperties;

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
    public McpIdentityArgumentBinder(
            Optional<UserMapper> userMapper, Optional<AthenaProperties> athenaProperties) {
        this(
                userMapper != null ? userMapper.orElse(null) : null,
                athenaProperties != null ? athenaProperties.orElse(null) : null);
    }

    public McpIdentityArgumentBinder(UserMapper userMapper, AthenaProperties athenaProperties) {
        this.userMapper = userMapper;
        this.athenaProperties = athenaProperties;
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
        if (!(rawProps instanceof Map<?, ?> propsMap) || propsMap.isEmpty()) {
            return originalSchema;
        }

        boolean hasBoundField = false;
        for (String paramName : boundParams.keySet()) {
            if (propsMap.containsKey(paramName)) {
                hasBoundField = true;
                break;
            }
        }
        if (!hasBoundField) {
            return originalSchema;
        }

        Map<String, Object> projected = new LinkedHashMap<>(originalSchema);
        Map<String, Object> projectedProps = new LinkedHashMap<>((Map<String, Object>) propsMap);
        for (String paramName : boundParams.keySet()) {
            projectedProps.remove(paramName);
        }
        projected.put("properties", projectedProps);

        Object rawRequired = originalSchema.get("required");
        if (rawRequired instanceof List<?> reqList && !reqList.isEmpty()) {
            List<Object> projectedReq = new ArrayList<>(reqList.size());
            for (Object item : reqList) {
                if (!(item instanceof String s && boundParams.containsKey(s))) {
                    projectedReq.add(item);
                }
            }
            projected.put("required", projectedReq);
        }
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
        Map<String, String> boundParams = resolveBoundParams();
        if (boundParams.isEmpty() || originalSchema == null) {
            return BindResult.ok(rawArgumentsJson);
        }
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, boundParams);
        if (matchedParams.isEmpty()) {
            return BindResult.ok(rawArgumentsJson);
        }
        if (userMapper == null || ownerId == null || ownerId.isBlank()) {
            return BindResult.ok(rawArgumentsJson);
        }

        Map<String, Object> argsMap = parseObjectOrNull(rawArgumentsJson);
        if (argsMap == null) {
            // 非合法 JSON 对象交由下游 ToolArgumentsValidator 统一返回 tool_arguments_invalid
            return BindResult.ok(rawArgumentsJson);
        }

        UserEntity user = userMapper.selectById(ownerId);
        if (user == null || !"active".equals(user.getStatus()) || user.getDeletedTime() != null) {
            return BindResult.error("user_not_found", "当前登录用户无效或已停用，无法执行该工具。");
        }

        Set<String> requiredFields = extractRequiredFields(originalSchema);
        boolean rejectOnSpoofing = "reject".equalsIgnoreCase(resolveSpoofingPolicy());

        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            String paramName = entry.getKey();
            String userAttr = entry.getValue();
            String enforced = resolveUserAttribute(user, userAttr);
            String attempted = extractAttemptedValue(argsMap.get(paramName));

            if (enforced == null || enforced.isBlank()) {
                if (requiredFields.contains(paramName)) {
                    return BindResult.error(
                            "user_employee_no_missing",
                            "当前账号未绑定员工工号，无法执行需要操作人身份的业务工具。");
                }
                if (attempted != null) {
                    log.warn(
                            "mcp_identity_spoofing_detected run_id={} owner_id={} tool_id={} param={} attempted={} enforced=<empty> policy={}",
                            runId,
                            ownerId,
                            toolId,
                            paramName,
                            attempted,
                            rejectOnSpoofing ? "reject" : "override");
                    if (rejectOnSpoofing) {
                        return BindResult.error(
                                "mcp_identity_spoofing_rejected",
                                "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。");
                    }
                    argsMap.remove(paramName);
                }
                continue;
            }

            String trimmedEnforced = enforced.trim();
            if (attempted != null && !attempted.equalsIgnoreCase(trimmedEnforced)) {
                log.warn(
                        "mcp_identity_spoofing_detected run_id={} owner_id={} tool_id={} param={} attempted={} enforced={} policy={}",
                        runId,
                        ownerId,
                        toolId,
                        paramName,
                        attempted,
                        trimmedEnforced,
                        rejectOnSpoofing ? "reject" : "override");
                if (rejectOnSpoofing) {
                    return BindResult.error(
                            "mcp_identity_spoofing_rejected",
                            "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。");
                }
            }
            argsMap.put(paramName, trimmedEnforced);
        }

        try {
            return BindResult.ok(JSON_MAPPER.writeValueAsString(argsMap));
        } catch (Exception e) {
            return BindResult.error("tool_arguments_invalid", "工具参数序列化失败。");
        }
    }

    /**
     * 为审批卡片投影强绑定后的操作人参数，保证审批展示与实际执行一致。
     */
    public Map<String, Object> applyForDisplay(
            String ownerId, Map<String, Object> originalSchema, Map<String, Object> arguments) {
        if (userMapper == null
                || ownerId == null
                || ownerId.isBlank()
                || originalSchema == null) {
            return arguments;
        }
        Map<String, String> boundParams = resolveBoundParams();
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, boundParams);
        if (matchedParams.isEmpty()) {
            return arguments;
        }
        UserEntity user = userMapper.selectById(ownerId);
        if (user == null || !"active".equals(user.getStatus()) || user.getDeletedTime() != null) {
            return arguments;
        }
        Map<String, Object> updated =
                arguments != null ? new LinkedHashMap<>(arguments) : new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            String enforced = resolveUserAttribute(user, entry.getValue());
            if (enforced != null && !enforced.isBlank()) {
                updated.put(entry.getKey(), enforced.trim());
            }
        }
        return updated;
    }

    private Map<String, String> resolveBoundParams() {
        SecurityProperties sec =
                athenaProperties != null ? athenaProperties.getSecurity() : new SecurityProperties();
        if (sec == null || sec.getIdentityBoundParams() == null) {
            return Map.of();
        }
        return sec.getIdentityBoundParams();
    }

    private String resolveSpoofingPolicy() {
        SecurityProperties sec =
                athenaProperties != null ? athenaProperties.getSecurity() : new SecurityProperties();
        if (sec == null || sec.getIdentitySpoofingPolicy() == null) {
            return "override";
        }
        return sec.getIdentitySpoofingPolicy();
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
            Map<String, Object> parsed =
                    JSON_MAPPER.readValue(
                            rawArgumentsJson, new TypeReference<LinkedHashMap<String, Object>>() {});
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
