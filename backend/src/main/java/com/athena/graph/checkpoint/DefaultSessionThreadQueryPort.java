package com.athena.graph.checkpoint;

import com.athena.common.Ids;
import com.athena.common.session.SessionThreadQueryPort;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link SessionThreadQueryPort} 的默认持久化实现。
 */
@Component
public class DefaultSessionThreadQueryPort implements SessionThreadQueryPort {

    private static final Logger log = LoggerFactory.getLogger(DefaultSessionThreadQueryPort.class);
    private static final String MAIN_BRANCH_NAME = "main";
    private static final String INVALID_WORKFLOW_VERSION = "invalid_workflow_version";

    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphVersionMapper graphVersionMapper;
    private final GraphDefinitionMapper graphDefinitionMapper;

    public DefaultSessionThreadQueryPort(
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphVersionMapper graphVersionMapper,
            GraphDefinitionMapper graphDefinitionMapper) {
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.graphDefinitionMapper = graphDefinitionMapper;
    }

    @Override
    public Optional<SessionThreadRef> findBySessionId(String sessionId) {
        ThreadEntity thread = threadMapper.selectBySessionId(sessionId);
        if (thread == null) {
            return Optional.empty();
        }
        SessionWorkflowRef workflow = resolveWorkflowRef(thread.getDefaultGraphVersionId());
        return Optional.of(new SessionThreadRef(thread.getId(), thread.getActiveBranchId(), workflow));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SessionThreadRef initializeWorkflowThread(InitializeWorkflowThreadCommand command) {
        String sessionId = command.sessionId();
        String ownerId = command.ownerId();
        String graphVersionId = command.graphVersionId();
        Instant now = command.now();

        GraphVersionEntity version = graphVersionMapper.selectById(graphVersionId);
        if (version == null || version.getStatus() != GraphVersionStatus.PUBLISHED) {
            log.warn(
                    "workflow_thread_init_rejected session_id={} graph_version_id={} reason={}",
                    sessionId,
                    graphVersionId,
                    version == null ? "version_not_found" : "version_not_published");
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_WORKFLOW_VERSION);
        }
        GraphDefinitionEntity def = graphDefinitionMapper.selectById(version.getGraphId());
        if (def == null || def.getKind() != GraphKind.DECLARATIVE || def.getArchivedAt() != null) {
            String reason = def == null
                    ? "definition_not_found"
                    : def.getKind() != GraphKind.DECLARATIVE ? "not_declarative" : "definition_archived";
            log.warn(
                    "workflow_thread_init_rejected session_id={} graph_id={} graph_version_id={} reason={}",
                    sessionId,
                    version.getGraphId(),
                    graphVersionId,
                    reason);
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_WORKFLOW_VERSION);
        }

        ThreadEntity thread = new ThreadEntity();
        thread.setId(Ids.newId("thr"));
        thread.setSessionId(sessionId);
        thread.setOwnerId(ownerId);
        thread.setDefaultGraphVersionId(version.getId());
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        threadMapper.insert(thread);

        ThreadBranchEntity branch = new ThreadBranchEntity();
        branch.setId(Ids.newId("br"));
        branch.setThreadId(thread.getId());
        branch.setName(MAIN_BRANCH_NAME);
        branch.setGraphVersionId(version.getId());
        branch.setStatus(ThreadBranchStatus.ACTIVE);
        branch.setCreatedAt(now);
        branch.setUpdatedAt(now);
        threadBranchMapper.insert(branch);

        thread.setActiveBranchId(branch.getId());
        thread.setUpdatedAt(now);
        threadMapper.updateById(thread);

        log.info(
                "workflow_thread_initialized session_id={} thread_id={} branch_id={} graph_id={} graph_version_id={}",
                sessionId,
                thread.getId(),
                branch.getId(),
                def.getId(),
                version.getId());
        SessionWorkflowRef workflow =
                new SessionWorkflowRef(def.getId(), version.getId(), def.getSlug(), def.getName());
        return new SessionThreadRef(thread.getId(), branch.getId(), workflow);
    }

    @Nullable
    private SessionWorkflowRef resolveWorkflowRef(@Nullable String graphVersionId) {
        if (graphVersionId == null || graphVersionId.isBlank()) {
            return null;
        }
        GraphVersionEntity version = graphVersionMapper.selectById(graphVersionId);
        if (version == null || version.getGraphId() == null) {
            return null;
        }
        GraphDefinitionEntity def = graphDefinitionMapper.selectById(version.getGraphId());
        if (def == null || def.getKind() != GraphKind.DECLARATIVE) {
            return null;
        }
        return new SessionWorkflowRef(def.getId(), version.getId(), def.getSlug(), def.getName());
    }
}
