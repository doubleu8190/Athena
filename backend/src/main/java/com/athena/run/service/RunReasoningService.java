package com.athena.run.service;

import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.session.entity.SessionEntity;
import com.athena.session.service.SessionAccessService;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RunReasoningService {

    private final WorkflowQueryFacade workflowQueryFacade;
    private final SessionAccessService sessionAccessService;

    public RunReasoningService(
            WorkflowQueryFacade workflowQueryFacade,
            SessionAccessService sessionAccessService) {
        this.workflowQueryFacade = workflowQueryFacade;
        this.sessionAccessService = sessionAccessService;
    }

    public ReasoningPage listRounds(
            String sessionId, String ownerId, String runId, int afterRound, int limit) {
        if (afterRound < 0 || limit < 1 || limit > 20) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_reasoning_query_invalid");
        }
        GraphRunEntity run = workflowQueryFacade.findRun(runId).orElse(null);
        SessionEntity session = sessionAccessService.findById(sessionId);
        if (run == null
                || !sessionId.equals(run.getSessionId())
                || !ownerId.equals(run.getOwnerId())
                || session == null
                || session.getDeletedAt() != null
                || !ownerId.equals(session.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        List<RunStepMetricEntity> fetched = workflowQueryFacade.listReasoningRounds(runId, afterRound, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<RunStepMetricEntity> page = hasMore ? fetched.subList(0, limit) : fetched;
        List<ReasoningRound> items = new ArrayList<>(page.size());
        for (int index = 0; index < page.size(); index++) {
            items.add(new ReasoningRound(afterRound + index + 1, page.get(index).getReasoningText()));
        }
        Integer nextAfter = hasMore && !page.isEmpty() ? afterRound + page.size() : null;
        return new ReasoningPage(items, nextAfter);
    }

    public record ReasoningRound(int roundNo, String text) {
    }

    public record ReasoningPage(List<ReasoningRound> items, Integer nextAfterRound) {
    }
}
