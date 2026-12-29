package com.athena.graph.runtime;

import java.time.Instant;
import java.util.Objects;

/**
 * 图运行执行的生命周期控制信息。
 *
 * @param cancellationToken 与当前租约绑定的取消令牌
 * @param deadlineAt 执行截止时间；为 {@code null} 时表示未设置硬截止时间
 */
public record ExecutionLifecycle(CancellationToken cancellationToken, Instant deadlineAt) {

    /** 校验取消令牌非空。 */
    public ExecutionLifecycle {
        Objects.requireNonNull(cancellationToken, "cancellationToken");
    }

    /**
     * 基于执行身份创建带默认取消令牌的生命周期控制对象。
     *
     * @param identity 执行身份
     * @param deadlineAt 执行截止时间；可为空
     * @return 对应的生命周期控制对象
     */
    public static ExecutionLifecycle forIdentity(ExecutionIdentity identity, Instant deadlineAt) {
        Objects.requireNonNull(identity, "identity");
        CancellationToken token =
                new CancellationToken(
                        identity.runId(), identity.workerId(), identity.executionEpoch());
        return new ExecutionLifecycle(token, deadlineAt);
    }
}
