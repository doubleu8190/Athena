package com.athena.graph.studio;

import java.util.List;

/**
 * 面向普通用户的已发布声明式工作流查询响应模型。
 */
public final class PublishedWorkflowModels {

    private PublishedWorkflowModels() {}

    /**
     * 已发布声明式工作流摘要信息。
     *
     * @param id 工作流定义 ID
     * @param slug 工作流唯一标识
     * @param name 工作流展示名称
     * @param description 工作流描述（空值归一化为空字符串）
     * @param activeVersionId 当前生效的已发布版本 ID
     * @param nodeCount 节点总数
     * @param hasHumanTask 是否包含人工审阅节点
     */
    public record PublishedWorkflowSummary(
            String id,
            String slug,
            String name,
            String description,
            String activeVersionId,
            int nodeCount,
            boolean hasHumanTask) {}

    /**
     * 已发布声明式工作流列表响应。
     *
     * @param items 工作流摘要列表
     */
    public record PublishedWorkflowListResponse(List<PublishedWorkflowSummary> items) {}
}
