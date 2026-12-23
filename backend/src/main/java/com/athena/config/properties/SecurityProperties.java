package com.athena.config.properties;

import com.athena.common.enums.IdentitySpoofingPolicy;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.security")
public record SecurityProperties(
        Map<String, String> identityBoundParams,
        @DefaultValue("override") IdentitySpoofingPolicy identitySpoofingPolicy,
        String mcpIdentitySigningSecret) {

    @ConstructorBinding
    public SecurityProperties {
        identityBoundParams = identityBoundParams != null
                ? new LinkedHashMap<>(identityBoundParams)
                : defaultIdentityBoundParams();
        if (identitySpoofingPolicy == null) {
            identitySpoofingPolicy = IdentitySpoofingPolicy.OVERRIDE;
        }
        mcpIdentitySigningSecret = (mcpIdentitySigningSecret != null && !mcpIdentitySigningSecret.isBlank())
                ? mcpIdentitySigningSecret.trim()
                : null;
    }

    public SecurityProperties(
            Map<String, String> identityBoundParams,
            IdentitySpoofingPolicy identitySpoofingPolicy) {
        this(identityBoundParams, identitySpoofingPolicy, null);
    }

    public static Map<String, String> defaultIdentityBoundParams() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("operator_id", "employee_no");
        map.put("operator_no", "employee_no");
        map.put("auditor_no", "employee_no");
        map.put("applicant_no", "employee_no");
        map.put("requester_no", "employee_no");
        return map;
    }

    public static SecurityProperties defaults() {
        return new SecurityProperties(defaultIdentityBoundParams(), IdentitySpoofingPolicy.OVERRIDE, null);
    }
}
