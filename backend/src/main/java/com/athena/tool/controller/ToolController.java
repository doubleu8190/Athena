package com.athena.tool.controller;

import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.tool.model.ToolModels.AdminToolBatchApprovalResponse;
import com.athena.tool.model.ToolModels.AdminToolBatchMainAgentBindingResponse;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolBatchMainAgentBindingRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.tool.model.ToolModels.ToolSummaryTemplateGenerateResponse;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.tool.service.ToolGovernanceService;

/**
 * 管理员工具治理 HTTP 控制器。
 */
@RestController
public class ToolController {

    private final ToolGovernanceService toolGovernanceService;

    public ToolController(ToolGovernanceService toolGovernanceService) {
        this.toolGovernanceService = toolGovernanceService;
    }

    @GetMapping("/api/v1/admin/tools")
    public ResponseEntity<AdminToolListResponse> listAdminTools(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize,
            @RequestParam(name = "server_id", required = false) String serverId,
            @RequestParam(name = "bound_to_main_agent", required = false) Boolean boundToMainAgent) {
        AdminToolListResponse resp = toolGovernanceService.listAdminTools(
                AuthPrecheckFilter.requireAuth(request, "authentication_required"),
                page,
                pageSize,
                serverId,
                boundToMainAgent);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(resp);
    }

    @GetMapping("/api/v1/admin/tools/{tool_id}")
    public ResponseEntity<AdminToolResponse> getAdminTool(
            HttpServletRequest request, @PathVariable("tool_id") String toolId) {
        AdminToolResponse resp = toolGovernanceService
                .getAdminTool(AuthPrecheckFilter.requireAuth(request, "authentication_required"), toolId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(resp);
    }

    /**
     * 单事务原子批量切换目标 MCP 工具的审批开关，任一工具不存在则整批回滚。
     */
    @PatchMapping("/api/v1/admin/tools/batch-approval")
    public ResponseEntity<AdminToolBatchApprovalResponse> batchUpdateApproval(
            HttpServletRequest request, @RequestBody ToolBatchApprovalRequest body) {
        List<AdminToolResponse> items = toolGovernanceService
                .batchUpdateToolApproval(AuthPrecheckFilter.requireAuth(request, "authentication_required"), body);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new AdminToolBatchApprovalResponse(items.size(), items));
    }

    /**
     * 单事务原子批量切换目标 MCP 工具的主 Agent 绑定状态，任一工具不存在则整批回滚。
     */
    @PatchMapping("/api/v1/admin/tools/batch-main-agent-binding")
    public ResponseEntity<AdminToolBatchMainAgentBindingResponse> batchUpdateMainAgentBinding(
            HttpServletRequest request, @RequestBody ToolBatchMainAgentBindingRequest body) {
        List<AdminToolResponse> items = toolGovernanceService.batchUpdateToolMainAgentBinding(
                AuthPrecheckFilter.requireAuth(request, "authentication_required"), body);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new AdminToolBatchMainAgentBindingResponse(items.size(), items));
    }

    /**
     * 局部更新单个工具的审批开关及业务化展示元信息。
     */
    @PatchMapping("/api/v1/admin/tools/{tool_id}")
    public ResponseEntity<AdminToolResponse> updateToolPolicy(
            HttpServletRequest request,
            @PathVariable("tool_id") String toolId,
            @RequestBody JsonNode body) {
        ToolMetadataPatch patch = ToolMetadataPatch.fromJsonNode(body);
        AdminToolResponse resp = toolGovernanceService
                .updateToolMetadata(AuthPrecheckFilter.requireAuth(request, "authentication_required"), toolId, patch);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(resp);
    }

    /**
     * 调用系统默认模型生成审批摘要模板，仅返回生成结果，不写入数据库。
     */
    @PostMapping("/api/v1/admin/tools/{tool_id}/generate-approval-summary-template")
    public ResponseEntity<ToolSummaryTemplateGenerateResponse> generateApprovalSummaryTemplate(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("tool_id") String toolId) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        ToolSummaryTemplateGenerateResponse resp = toolGovernanceService.generateApprovalSummaryTemplate(
                AuthPrecheckFilter.requireAuth(request, "authentication_required"), toolId);
        return ResponseEntity.ok().body(resp);
    }

    /**
     * 调用系统默认模型生成结果摘要模板，仅返回生成结果，不写入数据库。
     */
    @PostMapping("/api/v1/admin/tools/{tool_id}/generate-result-summary-template")
    public ResponseEntity<ToolSummaryTemplateGenerateResponse> generateResultSummaryTemplate(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("tool_id") String toolId) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        ToolSummaryTemplateGenerateResponse resp = toolGovernanceService.generateResultSummaryTemplate(
                AuthPrecheckFilter.requireAuth(request, "authentication_required"), toolId);
        return ResponseEntity.ok().body(resp);
    }

}
