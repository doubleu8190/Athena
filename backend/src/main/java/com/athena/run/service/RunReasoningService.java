package com.athena.run.service;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.service.SessionAccessService;
import com.athena.web.DomainException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RunReasoningService {

    private final GraphRunMapper graphRunMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final SessionAccessService sessionAccessService;

    public RunReasoningService(
            GraphRunMapper graphRunMapper,
            RunStepMetricMapper stepMetricMapper,
            SessionAccessService sessionAccessService) {
        this.graphRunMapper = graphRunMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.sessionAccessService = sessionAccessService;
    }

    public ReasoningPage listRounds(
            String sessionId, String ownerId, String runId, int afterRound, int limit) {
        if (afterRound < 0 || limit < 1 || limit > 20) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_reasoning_query_invalid");
        }
        GraphRunEntity run = graphRunMapper.selectById(runId);
        SessionEntity session = sessionAccessService.findById(sessionId);
        if (run == null
                || !sessionId.equals(run.getSessionId())
                || !ownerId.equals(run.getOwnerId())
                || session == null
                || session.getDeletedAt() != null
                || !ownerId.equals(session.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        List<RunStepMetricEntity> fetched = stepMetricMapper.listReasoningRounds(runId, afterRound, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<RunStepMetricEntity> page = hasMore ? fetched.subList(0, limit) : fetched;
        List<ReasoningRound> items = page.stream()
                .map(row -> new ReasoningRound(row.getSuperstep(), row.getReasoningText()))
                .toList();
        Integer nextAfter = hasMore && !page.isEmpty() ? page.getLast().getSuperstep() : null;
        return new ReasoningPage(items, nextAfter);
    }

    public record ReasoningRound(int roundNo, String text) {
    }

    public record ReasoningPage(List<ReasoningRound> items, Integer nextAfterRound) {
    }
}
