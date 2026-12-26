package com.athena.common.store;

import java.util.Set;

public record StoreAccessContext(
        String actorId,
        String orgId,
        Set<String> departmentIds,
        Set<String> roles,
        boolean superAdmin) {

    public StoreAccessContext {
        departmentIds = departmentIds == null ? Set.of() : Set.copyOf(departmentIds);
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static StoreAccessContext superAdmin(String actorId, String orgId) {
        return new StoreAccessContext(actorId, orgId, Set.of(), Set.of(), true);
    }

    public static StoreAccessContext user(
            String actorId, String orgId, Set<String> departmentIds, Set<String> roles) {
        return new StoreAccessContext(actorId, orgId, departmentIds, roles, false);
    }
}
