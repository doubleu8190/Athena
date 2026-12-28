package com.athena.memory.store;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record StoreItemAcl(
        @JsonProperty("visibility") String visibility,
        @JsonProperty("owner_id") String ownerId,
        @JsonProperty("department_ids") List<String> departmentIds,
        @JsonProperty("role_ids") List<String> roleIds) {

    public static final StoreItemAcl EMPTY = new StoreItemAcl(null, null, List.of(), List.of());

    public StoreItemAcl {
        departmentIds = departmentIds == null ? List.of() : List.copyOf(departmentIds);
        roleIds = roleIds == null ? List.of() : List.copyOf(roleIds);
    }
}
