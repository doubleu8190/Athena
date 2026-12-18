package com.athena.run.service;

import java.util.Optional;

/**
 * Run Redis Streams 键名、元数据字段与版本化游标协议工具类。
 * 所有涉及同一 Run 的键均使用 {run_id} hash tag，确保在 Redis Cluster 中落入同一 slot 以支持多键 Lua 脚本。
 */
public final class RunStreamProtocol {

    public static final String CURSOR_VERSION = "v1";

    public static final String FIELD_STREAM_INSTANCE_ID = "stream_instance_id";
    public static final String FIELD_EXECUTION_EPOCH = "execution_epoch";
    public static final String FIELD_EPOCH_START_ID = "epoch_start_id";
    public static final String FIELD_COMPLETENESS = "completeness";
    public static final String FIELD_INCOMPLETE_REASON = "incomplete_reason";
    public static final String COMPLETENESS_COMPLETE = "complete";
    public static final String KIND_EPOCH_STARTED = "epoch_started";
    public static final String KIND_TEXT_DELTA = "text_delta";
    public static final String KIND_REASONING_DELTA = "reasoning_delta";
    public static final String KIND_RUN_EVENT = "run_event";
    public static final String NOTIFY_CHANNEL_PREFIX = "athena:run:stream-notify";

    private RunStreamProtocol() {}

    public static String streamKey(String runId) {
        return "athena:run:{" + runId + "}:stream";
    }

    public static String metaKey(String runId) {
        return "athena:run:{" + runId + "}:stream-meta";
    }

    public static String epochKey(String runId) {
        return "athena:run:{" + runId + "}:stream-epoch";
    }

    public static String notifyChannelForShard(int shard) {
        return NOTIFY_CHANNEL_PREFIX + ":" + Math.max(0, shard);
    }

    public static String notifyChannel(String runId, int shardCount) {
        int effectiveShards = Math.max(1, shardCount);
        if (effectiveShards == 1 || runId == null) {
            return notifyChannelForShard(0);
        }
        int shard = Math.floorMod(runId.hashCode(), effectiveShards);
        return notifyChannelForShard(shard);
    }

    public static String formatCursor(String instanceId, String redisStreamId) {
        if (instanceId == null || instanceId.isBlank() || parseStreamId(redisStreamId) == null) {
            return null;
        }
        return CURSOR_VERSION + ":" + instanceId + ":" + redisStreamId;
    }

    public static Optional<ParsedCursor> parseCursor(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        String prefix = CURSOR_VERSION + ":";
        if (!trimmed.startsWith(prefix)) {
            return Optional.empty();
        }
        String rest = trimmed.substring(prefix.length());
        int sep = rest.indexOf(':');
        if (sep <= 0 || sep >= rest.length() - 1) {
            return Optional.empty();
        }
        String instanceId = rest.substring(0, sep);
        String streamId = rest.substring(sep + 1);
        if (instanceId.isBlank() || streamId.indexOf(':') >= 0 || parseStreamId(streamId) == null) {
            return Optional.empty();
        }
        return Optional.of(new ParsedCursor(instanceId, streamId));
    }

    /** 按 Redis Stream ID 的两段无符号/非负 64 位整数（ms-seq）精确比较大小。 */
    public static int compareStreamIds(String a, String b) {
        long[] pa = parseStreamId(a);
        long[] pb = parseStreamId(b);
        if (pa == null || pb == null) {
            throw new IllegalArgumentException("Invalid Redis stream ID: a=" + a + ", b=" + b);
        }
        int cmp = Long.compareUnsigned(pa[0], pb[0]);
        if (cmp != 0) {
            return cmp;
        }
        return Long.compareUnsigned(pa[1], pb[1]);
    }

    public static long[] parseStreamId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int dash = raw.indexOf('-');
        if (dash <= 0 || dash >= raw.length() - 1) {
            return null;
        }
        try {
            long ms = Long.parseLong(raw, 0, dash, 10);
            long seq = Long.parseLong(raw, dash + 1, raw.length(), 10);
            if (ms < 0L || seq < 0L) {
                return null;
            }
            return new long[] {ms, seq};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public record ParsedCursor(String instanceId, String redisStreamId) {}
}
