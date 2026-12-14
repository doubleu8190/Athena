package com.athena.run.service;

import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunStreamProtocol.ParsedCursor;
import com.athena.run.service.RunStreamService.SseSession;
import com.athena.run.service.RunStreamSnapshotSupport.StreamMeta;
import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Run SSE 游标续传、Bootstrap 水位重放、XREAD 实时批处理与数据库周期对账辅助器。
 */
final class RunStreamReplaySupport {

    enum ReconcileOutcome {
        CONTINUE,
        REBOOTSTRAP,
        TERMINATED
    }

    private final RunMapper runMapper;
    private final RunReasoningMapper runReasoningMapper;
    private final StringRedisTemplate redisTemplate;
    private final RunEventPublisher eventPublisher;
    private final RunStreamSnapshotSupport snapshotSupport;
    private final int readCount;
    private final long maxBatchBytes;

    RunStreamReplaySupport(
            RunMapper runMapper,
            RunReasoningMapper runReasoningMapper,
            StringRedisTemplate redisTemplate,
            RunEventPublisher eventPublisher,
            RunStreamSnapshotSupport snapshotSupport,
            int readCount,
            long maxBatchBytes) {
        this.runMapper = runMapper;
        this.runReasoningMapper = runReasoningMapper;
        this.redisTemplate = redisTemplate;
        this.eventPublisher = eventPublisher;
        this.snapshotSupport = snapshotSupport;
        this.readCount = readCount;
        this.maxBatchBytes = maxBatchBytes;
    }

    boolean tryResumeFromCursor(SseSession session, String resumeCursor) throws IOException {
        if (redisTemplate == null || resumeCursor == null || resumeCursor.isBlank()) {
            return false;
        }
        Optional<ParsedCursor> parsedOpt = RunStreamProtocol.parseCursor(resumeCursor);
        if (parsedOpt.isEmpty()) {
            return false;
        }
        ParsedCursor parsed = parsedOpt.get();
        StreamMeta meta = snapshotSupport.readStreamMeta(session.runId);
        if (!isCursorWithinValidWindow(session.runId, parsed, meta)) {
            return false;
        }

        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null
                || RunStreamService.isTerminalOrWaiting(latest.getStatus())
                || RunStreamSnapshotSupport.executionEpochOf(latest) != meta.executionEpoch()) {
            return false;
        }

        applyResumedSessionState(session, latest, meta, parsed.redisStreamId());
        sendResumedFrames(session, latest, meta);
        return true;
    }

    boolean bootstrapSession(SseSession session) throws IOException {
        // 1. 先读取 Stream 元数据与尾部水位 H，再在短时只读查询中读取数据库权威快照
        StreamMeta meta = snapshotSupport.readStreamMeta(session.runId);
        String tailH = meta != null ? snapshotSupport.readTailStreamId(session.runId) : null;

        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            snapshotSupport.sendSseFrame(
                    session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return false;
        }

        long dbEpoch = RunStreamSnapshotSupport.executionEpochOf(latest);
        long snapshotEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        Set<Integer> savedRoundSet = savedRounds != null ? new HashSet<>(savedRounds) : Set.of();

        boolean cacheComplete = isBootstrapCacheComplete(latest, meta, dbEpoch);
        String incompleteReason = resolveIncompleteReason(cacheComplete, meta);

        session.executionEpoch = dbEpoch;
        session.status = latest.getStatus();
        session.cursor = Math.max(session.cursor, snapshotEventSeq);
        session.lastSnapshotEventSeq = snapshotEventSeq;
        session.streamInstanceId = meta != null ? meta.streamInstanceId() : null;

        Map<String, Object> snapshotPayload = snapshotSupport.buildSnapshotPayload(
                latest,
                session.sessionId,
                "reset",
                cacheComplete,
                incompleteReason,
                savedRounds != null ? savedRounds : List.of(),
                session.streamInstanceId);
        snapshotSupport.sendSseFrame(session, "snapshot", snapshotPayload, null);

        if (RunStreamService.isTerminalOrWaiting(session.status)) {
            return true;
        }

        boolean hasAssistantMessage = snapshotPayload.get("assistant_message_id") != null;
        if (shouldReplayBootstrapRange(cacheComplete, meta, tailH)) {
            replayRangeUntilWatermark(session, meta, tailH, savedRoundSet, hasAssistantMessage);
        }

        sendBootstrapCompleteFrame(session, cacheComplete, incompleteReason, meta, tailH);
        session.lastRedisId = tailH != null ? tailH : "0-0";
        return true;
    }

    private static boolean shouldReplayBootstrapRange(
            boolean cacheComplete, StreamMeta meta, String tailH) {
        return cacheComplete
                && meta != null
                && tailH != null
                && RunStreamProtocol.compareStreamIds(meta.epochStartId(), tailH) <= 0;
    }

    private void sendBootstrapCompleteFrame(
            SseSession session,
            boolean cacheComplete,
            String incompleteReason,
            StreamMeta meta,
            String tailH)
            throws IOException {
        String bootstrapCursor = cacheComplete && meta != null && tailH != null
                ? RunStreamProtocol.formatCursor(meta.streamInstanceId(), tailH)
                : null;
        Map<String, Object> bootstrapCompletePayload = new LinkedHashMap<>();
        bootstrapCompletePayload.put("cache_complete", cacheComplete);
        bootstrapCompletePayload.put("incomplete_reason", incompleteReason);
        bootstrapCompletePayload.put("stream_instance_id", session.streamInstanceId);
        snapshotSupport.sendSseFrame(
                session, "bootstrap_complete", bootstrapCompletePayload, bootstrapCursor);
    }

    boolean processXReadBatch(SseSession session, List<ByteRecord> records) throws IOException {
        long batchBytes = 0L;
        for (ByteRecord rec : records) {
            String entryId = rec.getId().getValue();
            Map<String, String> fields = RunStreamSnapshotSupport.decodeByteMap(rec.getValue());
            session.lastRedisId = entryId;
            batchBytes += RunStreamSnapshotSupport.estimateRecordBytes(fields);

            if (handleXReadRecord(session, entryId, fields)) {
                return true;
            }
            if (batchBytes >= maxBatchBytes) {
                break;
            }
        }
        return false;
    }

    ReconcileOutcome reconcileWithDatabase(SseSession session) throws IOException {
        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            snapshotSupport.sendSseFrame(
                    session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return ReconcileOutcome.TERMINATED;
        }
        long currentEpoch = RunStreamSnapshotSupport.executionEpochOf(latest);
        if (currentEpoch != session.executionEpoch) {
            return ReconcileOutcome.REBOOTSTRAP;
        }

        RunStatus currentStatus = latest.getStatus();
        long currentEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        if (RunStreamService.isTerminalOrWaiting(currentStatus)) {
            completeOnTerminalReconcile(session, latest, currentEpoch, currentStatus, currentEventSeq);
            return ReconcileOutcome.TERMINATED;
        }

        boolean statusChanged = !Objects.equals(currentStatus, session.status);
        boolean eventsAdvanced = currentEventSeq > session.lastSnapshotEventSeq;
        if (statusChanged || eventsAdvanced) {
            emitIncrementalReconcileSnapshot(session, latest, currentEpoch, currentStatus, currentEventSeq);
        }
        return ReconcileOutcome.CONTINUE;
    }

    private boolean isCursorWithinValidWindow(String runId, ParsedCursor parsed, StreamMeta meta) {
        if (meta == null || !meta.complete() || !parsed.instanceId().equals(meta.streamInstanceId())) {
            return false;
        }
        String tailId = snapshotSupport.readTailStreamId(runId);
        if (tailId == null || meta.epochStartId() == null) {
            return false;
        }
        return RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), meta.epochStartId()) >= 0
                && RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), tailId) <= 0;
    }

    private static void applyResumedSessionState(
            SseSession session, RunEntity latest, StreamMeta meta, String redisStreamId) {
        session.executionEpoch = meta.executionEpoch();
        session.status = latest.getStatus();
        session.streamInstanceId = meta.streamInstanceId();
        session.lastRedisId = redisStreamId;
        long latestEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        session.cursor = latestEventSeq;
        session.lastSnapshotEventSeq = latestEventSeq;
    }

    private void sendResumedFrames(SseSession session, RunEntity latest, StreamMeta meta)
            throws IOException {
        Map<String, Object> resumedPayload = new LinkedHashMap<>();
        resumedPayload.put("stream_instance_id", meta.streamInstanceId());
        resumedPayload.put("cache_complete", true);
        resumedPayload.put("status", latest.getStatus() != null ? latest.getStatus().value() : null);
        snapshotSupport.sendSseFrame(session, "stream_resumed", resumedPayload, null);

        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        snapshotSupport.sendSseFrame(
                session,
                "snapshot",
                snapshotSupport.buildSnapshotPayload(
                        latest,
                        session.sessionId,
                        "reconcile",
                        true,
                        null,
                        savedRounds != null ? savedRounds : List.of(),
                        meta.streamInstanceId()),
                null);
    }

    private static boolean isBootstrapCacheComplete(RunEntity latest, StreamMeta meta, long dbEpoch) {
        if (RunModels.STATUS_QUEUED.equals(latest.getStatus()) && meta == null) {
            return true;
        }
        return meta != null
                && meta.complete()
                && meta.executionEpoch() == dbEpoch
                && meta.epochStartId() != null
                && !meta.epochStartId().isBlank()
                && meta.streamInstanceId() != null
                && !meta.streamInstanceId().isBlank();
    }

    private static String resolveIncompleteReason(boolean cacheComplete, StreamMeta meta) {
        if (cacheComplete) {
            return null;
        }
        if (meta != null && meta.incompleteReason() != null && !meta.incompleteReason().isBlank()) {
            return meta.incompleteReason();
        }
        return "cache_unavailable";
    }

    private void replayRangeUntilWatermark(
            SseSession session,
            StreamMeta meta,
            String tailH,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        if (redisTemplate == null) {
            return;
        }
        String streamKey = RunStreamProtocol.streamKey(session.runId);
        Range<String> range = Range.closed(meta.epochStartId(), tailH);
        while (true) {
            List<MapRecord<String, Object, Object>> batch = redisTemplate.opsForStream()
                    .range(streamKey, range, Limit.limit().count(readCount));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            String lastId = replayBootstrapBatch(
                    session, meta.streamInstanceId(), batch, savedRoundSet, hasAssistantMessage);
            if (lastId == null || RunStreamProtocol.compareStreamIds(lastId, tailH) >= 0) {
                break;
            }
            range = Range.from(Range.Bound.exclusive(lastId)).to(Range.Bound.inclusive(tailH));
        }
    }

    private String replayBootstrapBatch(
            SseSession session,
            String instanceId,
            List<MapRecord<String, Object, Object>> batch,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        long batchBytes = 0L;
        String lastId = null;
        for (MapRecord<String, Object, Object> rec : batch) {
            String entryId = rec.getId().getValue();
            lastId = entryId;
            Map<String, String> fields = RunStreamSnapshotSupport.toStringMap(rec.getValue());
            batchBytes += RunStreamSnapshotSupport.estimateRecordBytes(fields);
            emitBootstrapRecord(
                    session, instanceId, entryId, fields, savedRoundSet, hasAssistantMessage);
            if (batchBytes >= maxBatchBytes) {
                break;
            }
        }
        return lastId;
    }

    private void emitBootstrapRecord(
            SseSession session,
            String instanceId,
            String entryId,
            Map<String, String> fields,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        String kind = fields.get("kind");
        if (RunStreamProtocol.KIND_EPOCH_STARTED.equals(kind)) {
            return;
        }
        if (RunStreamProtocol.KIND_RUN_EVENT.equals(kind)) {
            long seq = RunStreamSnapshotSupport.parseLongOr(fields.get("sequence"), 0L);
            if (seq > session.cursor) {
                snapshotSupport.replayPersistedEvents(session, session.sessionId);
            }
            return;
        }
        long entryEpoch = RunStreamSnapshotSupport.parseLongOr(fields.get("execution_epoch"), -1L);
        String text = fields.get("text");
        if (entryEpoch != session.executionEpoch || text == null || text.isEmpty()) {
            return;
        }
        int roundNo = (int) RunStreamSnapshotSupport.parseLongOr(fields.get("round_no"), 0L);
        long deltaSeq = RunStreamSnapshotSupport.parseLongOr(fields.get("delta_sequence"), 0L);
        String cursor = RunStreamProtocol.formatCursor(instanceId, entryId);
        if (RunStreamProtocol.KIND_REASONING_DELTA.equals(kind)
                && roundNo > 0
                && !savedRoundSet.contains(roundNo)) {
            sendDeltaFrame(session, "reasoning_delta", text, roundNo, deltaSeq, cursor, entryEpoch);
        } else if (RunStreamProtocol.KIND_TEXT_DELTA.equals(kind) && !hasAssistantMessage) {
            sendDeltaFrame(session, "text_delta", text, Math.max(1, roundNo), deltaSeq, cursor, entryEpoch);
        }
    }

    private boolean handleXReadRecord(SseSession session, String entryId, Map<String, String> fields)
            throws IOException {
        String kind = fields.get("kind");
        if (RunStreamProtocol.KIND_EPOCH_STARTED.equals(kind)) {
            long entryEpoch = RunStreamSnapshotSupport.parseLongOr(fields.get("execution_epoch"), -1L);
            return entryEpoch > session.executionEpoch;
        }
        if (RunStreamProtocol.KIND_RUN_EVENT.equals(kind)) {
            long seq = RunStreamSnapshotSupport.parseLongOr(fields.get("sequence"), 0L);
            if (seq == 0L || seq > session.cursor) {
                snapshotSupport.replayPersistedEvents(session, session.sessionId);
            }
            return false;
        }
        long entryEpoch = RunStreamSnapshotSupport.parseLongOr(fields.get("execution_epoch"), -1L);
        if (entryEpoch > session.executionEpoch) {
            return true;
        }
        if (entryEpoch < session.executionEpoch || !RunModels.STATUS_RUNNING.equals(session.status)) {
            return false;
        }
        String text = fields.get("text");
        if (text == null || text.isEmpty()) {
            return false;
        }
        int roundNo = (int) RunStreamSnapshotSupport.parseLongOr(fields.get("round_no"), 0L);
        long deltaSeq = RunStreamSnapshotSupport.parseLongOr(fields.get("delta_sequence"), 0L);
        String cursor = RunStreamProtocol.formatCursor(session.streamInstanceId, entryId);
        if (RunStreamProtocol.KIND_TEXT_DELTA.equals(kind)) {
            sendDeltaFrame(session, "text_delta", text, Math.max(1, roundNo), deltaSeq, cursor, entryEpoch);
        } else if (RunStreamProtocol.KIND_REASONING_DELTA.equals(kind) && roundNo > 0) {
            sendDeltaFrame(session, "reasoning_delta", text, roundNo, deltaSeq, cursor, entryEpoch);
        }
        return false;
    }

    private void sendDeltaFrame(
            SseSession session,
            String eventName,
            String text,
            int roundNo,
            long deltaSeq,
            String cursor,
            long entryEpoch)
            throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text);
        payload.put("round_no", roundNo);
        payload.put("delta_sequence", deltaSeq);
        snapshotSupport.sendSseFrame(session, eventName, payload, cursor, entryEpoch);
    }

    private void completeOnTerminalReconcile(
            SseSession session,
            RunEntity latest,
            long currentEpoch,
            RunStatus currentStatus,
            long currentEventSeq)
            throws IOException {
        session.status = currentStatus;
        session.lastSnapshotEventSeq = currentEventSeq;
        snapshotSupport.replayPersistedEvents(session, session.sessionId);
        StreamMeta meta = snapshotSupport.readStreamMeta(session.runId);
        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        boolean cacheComplete = meta != null && meta.complete() && meta.executionEpoch() == currentEpoch;
        snapshotSupport.sendSseFrame(
                session,
                "snapshot",
                snapshotSupport.buildSnapshotPayload(
                        latest,
                        session.sessionId,
                        "reconcile",
                        cacheComplete,
                        meta != null ? meta.incompleteReason() : null,
                        savedRounds != null ? savedRounds : List.of(),
                        session.streamInstanceId),
                null);
        eventPublisher.applyTerminalRetention(session.runId);
        session.emitter.complete();
    }

    private void emitIncrementalReconcileSnapshot(
            SseSession session,
            RunEntity latest,
            long currentEpoch,
            RunStatus currentStatus,
            long currentEventSeq)
            throws IOException {
        session.status = currentStatus;
        snapshotSupport.replayPersistedEvents(session, session.sessionId);
        session.lastSnapshotEventSeq = currentEventSeq;
        StreamMeta meta = snapshotSupport.readStreamMeta(session.runId);
        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        boolean cacheComplete = meta != null && meta.complete() && meta.executionEpoch() == currentEpoch;
        snapshotSupport.sendSseFrame(
                session,
                "snapshot",
                snapshotSupport.buildReconcileSnapshotPayload(
                        latest,
                        cacheComplete,
                        meta != null ? meta.incompleteReason() : null,
                        savedRounds != null ? savedRounds : List.of(),
                        session.streamInstanceId),
                null);
    }
}
