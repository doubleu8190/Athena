package com.athena.common.session;

import java.util.Optional;

public interface SessionThreadQueryPort {

    Optional<SessionThreadRef> findBySessionId(String sessionId);

    record SessionThreadRef(String threadId, String activeBranchId) {
    }
}
