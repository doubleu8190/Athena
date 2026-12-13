package com.athena.config.properties;

import com.athena.common.enums.IdentitySpoofingPolicy;
import java.util.LinkedHashMap;
import java.util.Map;

public class SecurityProperties {
    private Map<String, String> identityBoundParams = defaultIdentityBoundParams();
    private IdentitySpoofingPolicy identitySpoofingPolicy = IdentitySpoofingPolicy.OVERRIDE;

    private static Map<String, String> defaultIdentityBoundParams() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("operator_no", "employee_no");
        map.put("auditor_no", "employee_no");
        map.put("applicant_no", "employee_no");
        map.put("requester_no", "employee_no");
        return map;
    }

    public Map<String, String> getIdentityBoundParams() {
        return identityBoundParams;
    }

    public void setIdentityBoundParams(Map<String, String> identityBoundParams) {
        this.identityBoundParams =
                identityBoundParams != null
                        ? new LinkedHashMap<>(identityBoundParams)
                        : new LinkedHashMap<>();
    }

    public IdentitySpoofingPolicy getIdentitySpoofingPolicy() {
        return identitySpoofingPolicy;
    }

    public void setIdentitySpoofingPolicy(IdentitySpoofingPolicy identitySpoofingPolicy) {
        this.identitySpoofingPolicy =
                identitySpoofingPolicy != null
                        ? identitySpoofingPolicy
                        : IdentitySpoofingPolicy.OVERRIDE;
    }
}
