package com.athena.graph.runtime;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.StoreAccessContext;

/**
 * 图运行执行的安全与数据访问边界。
 *
 * @param rootPolicy 根级能力策略；为 {@code null} 时回退为 {@link CapabilityPolicy#defaults()}
 * @param storeAccessContext 存储访问上下文；可为空
 */
public record ExecutionSecurity(
        CapabilityPolicy rootPolicy, StoreAccessContext storeAccessContext) {

    /** 默认安全边界，使用默认能力策略且无访问主体上下文。 */
    public static final ExecutionSecurity DEFAULT =
            new ExecutionSecurity(CapabilityPolicy.defaults(), null);

    /** 规范化可空的根级能力策略。 */
    public ExecutionSecurity {
        rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
    }
}
