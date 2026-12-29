package com.athena.graph.studio;

import com.athena.graph.studio.PublishedWorkflowModels.PublishedWorkflowListResponse;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 面向已认证用户提供可用声明式工作流查询接口。
 */
@RestController
@RequestMapping("/api/v1/workflows")
public class UserWorkflowController {

    private final StudioGraphService studioGraphService;

    public UserWorkflowController(StudioGraphService studioGraphService) {
        this.studioGraphService = studioGraphService;
    }

    /**
     * 查询所有未归档且活跃版本已发布的声明式工作流列表。
     *
     * @param request HTTP 请求上下文，用于执行登录态预检
     * @return 已发布工作流列表响应
     */
    @GetMapping
    public PublishedWorkflowListResponse listPublishedWorkflows(HttpServletRequest request) {
        AuthPrecheckFilter.requireAuth(request);
        return studioGraphService.listPublishedDeclarativeWorkflows();
    }
}
