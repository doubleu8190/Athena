package com.athena.graph.checkpoint;

import com.athena.common.session.SessionThreadQueryPort;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DefaultSessionThreadQueryPort implements SessionThreadQueryPort {

    private final ThreadMapper threadMapper;

    @Autowired
    public DefaultSessionThreadQueryPort(ThreadMapper threadMapper) {
        this.threadMapper = threadMapper;
    }

    @Override
    public Optional<SessionThreadRef> findBySessionId(String sessionId) {
        ThreadEntity thread = threadMapper.selectBySessionId(sessionId);
        if (thread == null) {
            return Optional.empty();
        }
        return Optional.of(new SessionThreadRef(thread.getId(), thread.getActiveBranchId()));
    }
}
