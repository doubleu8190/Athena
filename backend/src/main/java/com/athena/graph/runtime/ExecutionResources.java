package com.athena.graph.runtime;

import com.athena.common.store.GraphStore;
import com.athena.graph.artifact.GraphArtifactStore;

import java.util.Objects;

/**
 * 图运行执行期依赖的外部存储与幂等作用域端口。
 *
 * @param graphStore 记忆存储端口；可为空
 * @param artifactStore 大对象产物存储端口；可为空
 * @param idempotencyScope 幂等作用域标识
 */
public record ExecutionResources(
        GraphStore graphStore,
        GraphArtifactStore artifactStore,
        IdempotencyScope idempotencyScope) {

    /** 校验幂等作用域非空。 */
    public ExecutionResources {
        Objects.requireNonNull(idempotencyScope, "idempotencyScope");
    }

    /**
     * 基于执行身份创建不含外部存储端口的默认资源集。
     *
     * @param identity 执行身份
     * @return 使用根幂等作用域的空资源集
     */
    public static ExecutionResources empty(ExecutionIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        return new ExecutionResources(
                null, null, IdempotencyScope.root(identity.threadId(), identity.runId()));
    }
}
