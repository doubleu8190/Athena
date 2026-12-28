package com.athena.graph.checkpoint;

import com.athena.graph.checkpoint.model.ResolvedInterruptRoute;
import com.athena.graph.core.InterruptSpec;

/**
 * 中断审批路由解析 SPI，由审批业务模块实现，供检查点层在创建审批工单时计算分派目标。
 */
@FunctionalInterface
public interface InterruptRoutingPort {
    /**
     * 根据发起人与中断规格解析审批路由结果。
     */
    ResolvedInterruptRoute resolve(String initiatorId, InterruptSpec spec);
}
