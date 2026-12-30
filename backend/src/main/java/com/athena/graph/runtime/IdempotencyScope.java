package com.athena.graph.runtime;

import com.athena.common.Hashes;

import java.util.Objects;

/**
 * 幂等键与确定性票据标识派生作用域。
 *
 * <p>任务级作用域直接以已包含 {@code threadId} 和 {@code checkpointNs} 的 {@code taskId} 作为根前缀， 避免重复哈希已有维度。
 * 调用方传入的非空 {@code taskId} 必须由 {@link DeterministicIds#taskId} 派生，不得使用跨线程可能重复的局部字面量。
 */
public record IdempotencyScope(String threadId, String taskId) {

    public IdempotencyScope {
        Objects.requireNonNull(threadId, "threadId");
        taskId = taskId == null ? "" : taskId;
    }

    public static IdempotencyScope root(String threadId) {
        return new IdempotencyScope(threadId, "");
    }

    /**
     * 创建绑定到指定全局唯一 {@code taskId} 的幂等作用域。
     *
     * @param threadId 所属线程标识
     * @param taskId 由 {@link DeterministicIds#taskId} 派生的全局唯一任务标识
     * @return 任务级幂等作用域
     */
    public static IdempotencyScope forTask(String threadId, String taskId) {
        return new IdempotencyScope(threadId, taskId);
    }

    public IdempotencyScope forTask(String targetTaskId) {
        return new IdempotencyScope(threadId, targetTaskId);
    }

    public String deriveKey(String operationKey) {
        String normalizedOp = operationKey == null ? "" : operationKey;
        return Hashes.sha256Hex(scopePrefix() + "|" + normalizedOp);
    }

    public String deriveKey(String domain, String operationKey) {
        String normalizedDomain = domain == null ? "" : domain;
        String normalizedOp = operationKey == null ? "" : operationKey;
        return Hashes.sha256Hex(scopePrefix() + "|" + normalizedDomain + "|" + normalizedOp);
    }

    public String derivePrefixedKey(PrefixedKeySpec spec) {
        Objects.requireNonNull(spec, "spec");
        String hex = deriveKey(spec.domain(), spec.operationKey());
        return spec.prefix() + hex.substring(0, Math.min(spec.hashLength(), hex.length()));
    }

    private String scopePrefix() {
        return taskId.isEmpty() ? threadId : taskId;
    }

    /**
     * 带前缀的确定性标识派生参数。
     *
     * @param prefix 标识前缀
     * @param domain 业务域标识，可为 {@code null}
     * @param operationKey 操作级唯一键，可为 {@code null}
     * @param hashLength 截取的十六进制哈希长度
     */
    public record PrefixedKeySpec(
            String prefix, String domain, String operationKey, int hashLength) {

        public PrefixedKeySpec {
            Objects.requireNonNull(prefix, "prefix");
        }
    }
}
