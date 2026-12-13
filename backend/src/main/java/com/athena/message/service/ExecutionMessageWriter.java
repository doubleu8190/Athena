package com.athena.message.service;

import com.athena.common.Ids;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 原子化分配 execution_messages.sequence 并落库的共享组件，防止主/子 Run 并发写入冲突。
 */
@Component
public class ExecutionMessageWriter {

    private final ExecutionMessageMapper executionMessageMapper;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public ExecutionMessageWriter(
            ExecutionMessageMapper executionMessageMapper,
            TransactionTemplate transactionTemplate) {
        this.executionMessageMapper =
                Objects.requireNonNull(
                        executionMessageMapper, "executionMessageMapper must not be null");
        this.transactionTemplate =
                Objects.requireNonNull(
                        transactionTemplate, "transactionTemplate must not be null");
    }

    public record WrittenExecutionMessage(String id, long sequence) {}

    /**
     * 在事务级咨询锁下为会话分配唯一递增的 execution_messages.sequence 并落库，返回消息 ID 与分配序号。
     */
    public WrittenExecutionMessage writePartsWithSequence(
            String id,
            String sessionId,
            String runId,
            ExecutionMessageRole role,
            List<MessagePart> parts,
            String toolCallId,
            String sourceMessageId,
            Instant now) {
        String msgId = id != null ? id : Ids.newId("emsg");
        ExecutionMessageEntity entity = new ExecutionMessageEntity();
        entity.setId(msgId);
        entity.setSessionId(sessionId);
        entity.setRunId(runId);
        entity.setThreadId(runId);
        entity.setRole(role);
        entity.setParts(parts != null ? parts : List.of());
        entity.setProtocolToolCallId(toolCallId);
        entity.setSourceMessageId(sourceMessageId);
        entity.setCreatedAt(now != null ? now : Instant.now());
        entity.setMetadata(Map.of());
        insertAtomically(entity);
        long seq = entity.getSequence() != null ? entity.getSequence() : 0L;
        return new WrittenExecutionMessage(msgId, seq);
    }

    public WrittenExecutionMessage writePartsWithSequence(
            String id,
            String sessionId,
            String runId,
            String role,
            List<MessagePart> parts,
            String toolCallId,
            String sourceMessageId,
            Instant now) {
        return writePartsWithSequence(
                id,
                sessionId,
                runId,
                ExecutionMessageRole.fromValue(role),
                parts,
                toolCallId,
                sourceMessageId,
                now);
    }

    /**
     * 在事务级咨询锁下为会话分配唯一递增的 execution_messages.sequence 并落库。
     */
    public String writeParts(
            String id,
            String sessionId,
            String runId,
            ExecutionMessageRole role,
            List<MessagePart> parts,
            String toolCallId,
            String sourceMessageId,
            Instant now) {
        return writePartsWithSequence(
                        id, sessionId, runId, role, parts, toolCallId, sourceMessageId, now)
                .id();
    }

    public String writeParts(
            String id,
            String sessionId,
            String runId,
            String role,
            List<MessagePart> parts,
            String toolCallId,
            String sourceMessageId,
            Instant now) {
        return writeParts(
                id,
                sessionId,
                runId,
                ExecutionMessageRole.fromValue(role),
                parts,
                toolCallId,
                sourceMessageId,
                now);
    }

    public String writeText(
            String sessionId, String runId, ExecutionMessageRole role, String text, Instant now) {
        return writeParts(
                null,
                sessionId,
                runId,
                role,
                MessagePart.textParts(text),
                null,
                null,
                now);
    }

    public String writeText(
            String sessionId, String runId, String role, String text, Instant now) {
        return writeText(sessionId, runId, ExecutionMessageRole.fromValue(role), text, now);
    }

    public String writeToolResult(
            String id,
            String sessionId,
            String runId,
            String toolCallId,
            String outputText,
            Instant now) {
        return writeParts(
                id,
                sessionId,
                runId,
                ExecutionMessageRole.TOOL,
                MessagePart.textParts(outputText),
                toolCallId,
                null,
                now);
    }

    private void insertAtomically(ExecutionMessageEntity entity) {
        if (entity == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> insertInternal(entity));
    }

    private void insertInternal(ExecutionMessageEntity entity) {
        if (entity.getSessionId() != null) {
            executionMessageMapper.advisoryLockSessionExecutionSequence(
                    "exec_seq:" + entity.getSessionId());
            long nextSeq =
                    executionMessageMapper.selectMaxSequenceBySessionId(entity.getSessionId()) + 1L;
            entity.setSequence(nextSeq);
        } else if (entity.getSequence() == null) {
            entity.setSequence(1L);
        }
        executionMessageMapper.insert(entity);
    }
}
