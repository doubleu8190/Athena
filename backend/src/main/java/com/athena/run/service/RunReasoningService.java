package com.athena.run.service;

import com.athena.run.enums.RunEventType;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunReasoningMapper.RoundRow;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RunReasoningService {

    private final RunMapper runMapper;
    private final RunReasoningMapper reasoningMapper;
    private final SessionMapper sessionMapper;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;

    public RunReasoningService(RunMapper runMapper, RunReasoningMapper reasoningMapper,
            SessionMapper sessionMapper, RunEventPublisher eventPublisher, Clock clock) {
        this.runMapper = runMapper;
        this.reasoningMapper = reasoningMapper;
        this.sessionMapper = sessionMapper;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean saveRound(String runId, String workerId, long epoch, int roundNo, String text) {
        // 与取消、重新抢占共用 Run 行锁。只有仍持有租约的主 Run 可以提交一轮。
        RunEntity run = runMapper.selectByIdForUpdate(runId);
        if (run == null || !Integer.valueOf(0).equals(run.getDepth())
                || run.getStatus() != RunStatus.RUNNING
                || !Objects.equals(workerId, run.getWorkerId())
                || !Long.valueOf(epoch).equals(run.getExecutionEpoch())
                || run.getLeaseExpiresAt() == null || !run.getLeaseExpiresAt().isAfter(clock.instant())) {
            return false;
        }
        if (reasoningMapper.insert(runId, roundNo, text) > 0) {
            // 提交后才通知在线客户端。事件只包含轮次号。
            eventPublisher.publish(runId, run.getSessionId(), RunEventType.RUN_REASONING_ROUND_SAVED,
                    Map.of("round_no", roundNo));
        }
        return true;
    }

    public ReasoningPage listRounds(
            String sessionId, String ownerId, String runId, int afterRound, int limit) {
        if (afterRound < 0 || limit < 1 || limit > 20) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_reasoning_query_invalid");
        }
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (run == null || !Integer.valueOf(0).equals(run.getDepth())
                || session == null || session.getDeletedAt() != null || !ownerId.equals(session.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        List<RoundRow> rows = reasoningMapper.listPage(runId, afterRound, limit);
        RoundRow last = rows.isEmpty() ? null : rows.getLast();
        return new ReasoningPage(rows.stream().map(row -> new ReasoningRound(row.roundNo(), row.content())).toList(),
                last != null && last.hasMore() ? last.roundNo() : null);
    }

    public record ReasoningRound(int roundNo, String text) {}

    public record ReasoningPage(List<ReasoningRound> items, Integer nextAfterRound) {}
}
