package com.athena.run.graph;

import com.athena.config.JacksonConfig;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.StreamMode;
import com.athena.run.service.RunStreamProtocol;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

public final class RedisGraphStreamSink implements GraphStreamSink {

    private static final Logger log = LoggerFactory.getLogger(RedisGraphStreamSink.class);

    private final String runId;
    private final String branchId;
    private final long executionEpoch;
    private final StringRedisTemplate redisTemplate;
    private final boolean suppressRealtime;
    private final AtomicLong seq = new AtomicLong(0L);

    public RedisGraphStreamSink(
            String runId,
            String branchId,
            long executionEpoch,
            StringRedisTemplate redisTemplate,
            boolean suppressRealtime) {
        this.runId = runId;
        this.branchId = branchId;
        this.executionEpoch = executionEpoch;
        this.redisTemplate = redisTemplate;
        this.suppressRealtime = suppressRealtime;
    }

    @Override
    public void emit(
            StreamMode mode,
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload) {
        if (suppressRealtime || redisTemplate == null || runId == null || runId.isBlank()) {
            return;
        }
        StreamMode effectiveMode = mode == null ? StreamMode.UPDATES : mode;
        long currentSeq = seq.incrementAndGet();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("mode", effectiveMode.value());
        fields.put("kind", event == null ? "" : event);
        fields.put("run_id", runId);
        fields.put("branch_id", branchId == null ? "" : branchId);
        fields.put("execution_epoch", String.valueOf(executionEpoch));
        fields.put("checkpoint_ns", checkpointNs == null ? "" : checkpointNs);
        fields.put("superstep", String.valueOf(superstep));
        fields.put("node_id", nodeId == null ? "" : nodeId);
        fields.put("seq", String.valueOf(currentSeq));
        fields.put("delta_sequence", String.valueOf(currentSeq));
        if (payload != null) {
            Object text = payload.get("text");
            if (text instanceof String s) {
                fields.put("text", s);
            }
            try {
                fields.put("payload_json", JacksonConfig.sharedJsonMapper().writeValueAsString(payload));
            } catch (Exception e) {
                fields.put("payload_json", "{}");
            }
        } else {
            fields.put("payload_json", "{}");
        }
        try {
            String streamKey = RunStreamProtocol.streamKey(runId);
            redisTemplate.opsForStream().add(streamKey, fields);
            redisTemplate.convertAndSend(RunStreamProtocol.NOTIFY_CHANNEL, runId);
        } catch (Exception e) {
            log.debug("graph_stream_emit_failed run_id={} event={} err={}", runId, event, e.getMessage());
        }
    }
}
