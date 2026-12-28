package com.athena.graph.core;

/**
 * 事务提交后回调执行 SPI，避免核心图引擎直接耦合 Spring 事务同步 API。
 */
@FunctionalInterface
public interface AfterCommitExecutor {

    AfterCommitExecutor IMMEDIATE = Runnable::run;

    /**
     * 在当前事务提交完成后执行指定动作；若无活跃事务则立即执行。
     */
    void executeAfterCommit(Runnable action);
}
