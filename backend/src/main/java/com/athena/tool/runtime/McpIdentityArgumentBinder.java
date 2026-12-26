package com.athena.tool.runtime;

import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SecurityProperties;
import com.athena.org.entity.UserEntity;
import com.athena.org.service.UserLookupService;
import com.athena.security.enums.UserStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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

    private static final Logger LOGGER = LoggerFactory.getLogger(McpIdentityArgumentBinder.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    // 复用 TypeReference 避免每次参数解析重复创建匿名类实例
    private static final TypeReference<LinkedHashMap<String, Object>> LINKED_MAP_TYPE = new TypeReference<>() {
    };

    private static final String SCHEMA_FIELD_PROPERTIES = "properties";
    private static final String SCHEMA_FIELD_REQUIRED = "required";

    private static final String ERROR_USER_NOT_FOUND = "user_not_found";
    private static final String ERROR_SPOOFING_REJECTED = "mcp_identity_spoofing_rejected";
    private static final String ERROR_EMPLOYEE_NO_MISSING = "user_employee_no_missing";
    private static final String ERROR_ARGUMENTS_INVALID = "tool_arguments_invalid";

    private static final String MESSAGE_USER_INVALID = "当前登录用户无效或已停用，无法执行该工具。";
    private static final String MESSAGE_SPOOFING_REJECTED = "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。";
    private static final String MESSAGE_EMPLOYEE_NO_MISSING = "当前账号未绑定员工工号，无法执行需要操作人身份的业务工具。";
    private static final String MESSAGE_SERIALIZE_FAILED = "工具参数序列化失败。";

    private static final String ATTR_EMPLOYEE_NO = "employee_no";
    private static final String ATTR_USER_ID = "user_id";
    private static final String ATTR_EMAIL = "email";
    private static final String ATTR_DISPLAY_NAME = "display_name";

    private static final String EMPTY_ENFORCED_MARKER = "<empty>";
    private static final String POLICY_REJECT = "reject";
    private static final String POLICY_OVERRIDE = "override";

    private final UserLookupService userLookupService;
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

    private record BindingContext(
            String runId,
            String ownerId,
            String toolId,
            UserEntity user,
            Set<String> requiredFields,
            boolean rejectOnSpoofing) {
    }

    @Autowired
    public McpIdentityArgumentBinder(UserLookupService userLookupService, SecurityProperties securityProperties) {
        this.userLookupService = userLookupService;
        this.securityProperties = securityProperties != null ? securityProperties : SecurityProperties.defaults();
    }

    public Set<String> resolveLockedFields(Map<String, Object> originalSchema) {
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, resolveBoundParams());
        return matchedParams.isEmpty() ? Set.of() : Set.copyOf(matchedParams.keySet());
    }

    public Map<String, Object> projectSchemaForModel(Map<String, Object> originalSchema) {
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, resolveBoundParams());
        if (matchedParams.isEmpty()) {
            return originalSchema;
        }
        Map<String, Object> projectedSchema = new LinkedHashMap<>(originalSchema);
        Map<String, Object> projectedProperties = extractPropertiesMap(originalSchema);
        matchedParams.keySet().forEach(projectedProperties::remove);
        projectedSchema.put(SCHEMA_FIELD_PROPERTIES, projectedProperties);
        projectRequiredList(originalSchema, projectedSchema, matchedParams);
        return projectedSchema;
    }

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
        Optional<Map<String, Object>> parsedArguments = parseArgumentsObject(rawArgumentsJson);
        if (parsedArguments.isEmpty()) {
            // 非合法 JSON 对象交由下游 ToolArgumentsValidator 统一返回 tool_arguments_invalid
            return BindResult.ok(rawArgumentsJson);
        }
        Optional<UserEntity> activeUser = loadActiveUser(ownerId);
        if (activeUser.isEmpty()) {
            return BindResult.error(ERROR_USER_NOT_FOUND, MESSAGE_USER_INVALID);
        }

        BindingContext context = new BindingContext(
                runId,
                ownerId,
                toolId,
                activeUser.get(),
                extractRequiredFields(originalSchema),
                resolveSpoofingPolicy() == IdentitySpoofingPolicy.REJECT);
        Map<String, Object> argumentsMap = parsedArguments.get();

        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            Optional<BindResult> failure = applySingleBinding(
                    context, entry.getKey(), entry.getValue(), argumentsMap);
            if (failure.isPresent()) {
                return failure.get();
            }
        }
        return serializeArguments(argumentsMap);
    }

    public Map<String, Object> applyForDisplay(
            String ownerId, Map<String, Object> originalSchema, Map<String, Object> arguments) {
        if (ownerId == null || ownerId.isBlank() || originalSchema == null) {
            return arguments;
        }
        Map<String, String> matchedParams = extractMatchedParams(originalSchema, resolveBoundParams());
        if (matchedParams.isEmpty()) {
            return arguments;
        }
        Optional<UserEntity> activeUser = loadActiveUser(ownerId);
        if (activeUser.isEmpty()) {
            return arguments;
        }
        Map<String, Object> updatedArguments = arguments != null
                ? new LinkedHashMap<>(arguments)
                : new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : matchedParams.entrySet()) {
            resolveUserAttribute(activeUser.get(), entry.getValue())
                    .ifPresent(enforcedValue -> updatedArguments.put(entry.getKey(), enforcedValue));
        }
        return updatedArguments;
    }

    private Optional<BindResult> applySingleBinding(
            BindingContext context,
            String paramName,
            String userAttributeName,
            Map<String, Object> argumentsMap) {
        Optional<String> enforcedOptional = resolveUserAttribute(context.user(), userAttributeName);
        Optional<String> attemptedOptional = extractAttemptedValue(argumentsMap.get(paramName));
        if (enforcedOptional.isEmpty()) {
            return handleMissingEnforcedAttribute(context, paramName, attemptedOptional, argumentsMap);
        }

        String enforcedValue = enforcedOptional.get();
        if (attemptedOptional.isPresent() && !attemptedOptional.get().equalsIgnoreCase(enforcedValue)) {
            Optional<BindResult> rejection = handleSpoofingAttempt(
                    context, paramName, attemptedOptional.get(), enforcedValue);
            if (rejection.isPresent()) {
                return rejection;
            }
        }
        argumentsMap.put(paramName, enforcedValue);
        return Optional.empty();
    }

    private Optional<BindResult> handleMissingEnforcedAttribute(
            BindingContext context,
            String paramName,
            Optional<String> attemptedOptional,
            Map<String, Object> argumentsMap) {
        if (context.requiredFields().contains(paramName)) {
            return Optional.of(BindResult.error(ERROR_EMPLOYEE_NO_MISSING, MESSAGE_EMPLOYEE_NO_MISSING));
        }
        if (attemptedOptional.isEmpty()) {
            return Optional.empty();
        }
        Optional<BindResult> rejection = handleSpoofingAttempt(
                context, paramName, attemptedOptional.get(), EMPTY_ENFORCED_MARKER);
        if (rejection.isPresent()) {
            return rejection;
        }
        argumentsMap.remove(paramName);
        return Optional.empty();
    }

    private static Optional<BindResult> handleSpoofingAttempt(
            BindingContext context,
            String paramName,
            String attemptedValue,
            String enforcedValue) {
        LOGGER.warn(
                "mcp_identity_spoofing_detected run_id={} owner_id={} tool_id={} param={} attempted={} enforced={} policy={}",
                context.runId(),
                context.ownerId(),
                context.toolId(),
                paramName,
                attemptedValue,
                enforcedValue,
                context.rejectOnSpoofing() ? POLICY_REJECT : POLICY_OVERRIDE);
        if (context.rejectOnSpoofing()) {
            return Optional.of(BindResult.error(ERROR_SPOOFING_REJECTED, MESSAGE_SPOOFING_REJECTED));
        }
        return Optional.empty();
    }

    private static BindResult serializeArguments(Map<String, Object> argumentsMap) {
        try {
            return BindResult.ok(JSON_MAPPER.writeValueAsString(argumentsMap));
        } catch (JsonProcessingException exception) {
            LOGGER.warn("mcp_identity_arguments_serialize_failed", exception);
            return BindResult.error(ERROR_ARGUMENTS_INVALID, MESSAGE_SERIALIZE_FAILED);
        }
    }

    private Optional<UserEntity> loadActiveUser(String ownerId) {
        UserEntity user = userLookupService.findById(ownerId);
        if (user == null || user.getStatus() != UserStatus.ACTIVE || user.getDeletedAt() != null) {
            return Optional.empty();
        }
        return Optional.of(user);
    }

    private Map<String, String> resolveBoundParams() {
        return securityProperties.identityBoundParams() != null
                ? securityProperties.identityBoundParams()
                : Map.of();
    }

    private IdentitySpoofingPolicy resolveSpoofingPolicy() {
        return securityProperties.identitySpoofingPolicy() != null
                ? securityProperties.identitySpoofingPolicy()
                : IdentitySpoofingPolicy.OVERRIDE;
    }

    private static Map<String, Object> extractPropertiesMap(Map<String, Object> originalSchema) {
        Object rawProperties = originalSchema.get(SCHEMA_FIELD_PROPERTIES);
        if (!(rawProperties instanceof Map<?, ?> propertiesMap)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> copy = new LinkedHashMap<>(propertiesMap.size());
        for (Map.Entry<?, ?> entry : propertiesMap.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    private static void projectRequiredList(
            Map<String, Object> originalSchema,
            Map<String, Object> projectedSchema,
            Map<String, String> boundParams) {
        Object rawRequired = originalSchema.get(SCHEMA_FIELD_REQUIRED);
        if (!(rawRequired instanceof List<?> requiredList) || requiredList.isEmpty()) {
            return;
        }
        List<Object> projectedRequired = new ArrayList<>(requiredList.size());
        for (Object item : requiredList) {
            if (!(item instanceof String fieldName && boundParams.containsKey(fieldName))) {
                projectedRequired.add(item);
            }
        }
        projectedSchema.put(SCHEMA_FIELD_REQUIRED, projectedRequired);
    }

    private static Map<String, String> extractMatchedParams(
            Map<String, Object> originalSchema, Map<String, String> boundParams) {
        if (originalSchema == null || boundParams == null || boundParams.isEmpty()) {
            return Map.of();
        }
        Object rawProperties = originalSchema.get(SCHEMA_FIELD_PROPERTIES);
        if (!(rawProperties instanceof Map<?, ?> propertiesMap) || propertiesMap.isEmpty()) {
            return Map.of();
        }
        Map<String, String> matchedParams = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : boundParams.entrySet()) {
            if (propertiesMap.containsKey(entry.getKey())) {
                matchedParams.put(entry.getKey(), entry.getValue());
            }
        }
        return matchedParams;
    }

    private static Set<String> extractRequiredFields(Map<String, Object> originalSchema) {
        Object rawRequired = originalSchema.get(SCHEMA_FIELD_REQUIRED);
        if (!(rawRequired instanceof List<?> requiredList) || requiredList.isEmpty()) {
            return Set.of();
        }
        Set<String> requiredFields = new LinkedHashSet<>();
        for (Object item : requiredList) {
            if (item instanceof String fieldName && !fieldName.isBlank()) {
                requiredFields.add(fieldName);
            }
        }
        return requiredFields;
    }

    private static Optional<Map<String, Object>> parseArgumentsObject(String rawArgumentsJson) {
        if (rawArgumentsJson == null || rawArgumentsJson.isBlank()) {
            return Optional.of(new LinkedHashMap<>());
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(rawArgumentsJson, LINKED_MAP_TYPE);
            return Optional.of(parsed != null ? parsed : new LinkedHashMap<>());
        } catch (JsonProcessingException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> extractAttemptedValue(Object rawValue) {
        if (rawValue == null) {
            return Optional.empty();
        }
        String text = String.valueOf(rawValue).trim();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    private static Optional<String> resolveUserAttribute(UserEntity user, String userAttributeName) {
        if (user == null || userAttributeName == null) {
            return Optional.empty();
        }
        String value = switch (userAttributeName.trim().toLowerCase(Locale.ROOT)) {
            case ATTR_EMPLOYEE_NO -> user.getEmployeeNo();
            case ATTR_USER_ID -> user.getId();
            case ATTR_EMAIL -> user.getEmail();
            case ATTR_DISPLAY_NAME -> user.getDisplayName();
            default -> null;
        };
        if (value == null) {
            return Optional.empty();
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }
}
