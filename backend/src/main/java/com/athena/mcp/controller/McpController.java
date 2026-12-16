package com.athena.mcp.controller;

import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerEnabledRequest;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.McpServerUpdateRequest;
import com.athena.mcp.service.McpService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员 MCP Server 配置、启停、增量重发现与来源工具目录控制器（9 个端点）。
 */
@RestController
@RequestMapping("/api/v1/admin/mcp/servers")
public class McpController {

    private final McpService mcpService;

    public McpController(McpService mcpService) {
        this.mcpService = mcpService;
    }

    @PostMapping("")
    public ResponseEntity<McpServerResponse> registerServer(
            HttpServletRequest request, @RequestBody McpServerCreateRequest body) {
        McpServerResponse created = mcpService.registerMcp(AuthPrecheckFilter.requireAuth(request, "authentication_required"), body);
        return ResponseEntity.created(URI.create("/api/v1/admin/mcp/servers/" + created.id()))
                .body(created);
    }

    @GetMapping("")
    public McpServerListResponse listServers(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        return mcpService.listMcpServers(AuthPrecheckFilter.requireAuth(request, "authentication_required"), page, pageSize);
    }

    @GetMapping("/{server_id}")
    public McpServerResponse getServer(
            HttpServletRequest request, @PathVariable("server_id") String serverId) {
        return mcpService.getMcpServer(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId);
    }

    @PutMapping("/{server_id}")
    public McpServerResponse updateServer(
            HttpServletRequest request,
            @PathVariable("server_id") String serverId,
            @RequestBody McpServerUpdateRequest body) {
        return mcpService.updateMcp(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId, body);
    }

    @PatchMapping("/{server_id}")
    public McpServerResponse patchServer(
            HttpServletRequest request,
            @PathVariable("server_id") String serverId,
            @RequestBody JsonNode body) {
        McpServerPatchRequest patch = McpServerPatchRequest.fromJsonNode(body);
        return mcpService.patchMcp(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId, patch);
    }

    @PutMapping("/{server_id}/enabled")
    public McpServerResponse setServerEnabled(
            HttpServletRequest request,
            @PathVariable("server_id") String serverId,
            @RequestBody McpServerEnabledRequest body) {
        if (body == null || body.enabled() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        return mcpService.setMcpEnabled(
                AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId, body.enabled(), body.expectedConfigVersion());
    }

    @PostMapping("/{server_id}/rediscover")
    public McpServerResponse rediscoverServer(
            HttpServletRequest request, @PathVariable("server_id") String serverId) {
        return mcpService.rediscoverMcp(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId);
    }

    @DeleteMapping("/{server_id}")
    public ResponseEntity<Void> deleteServer(
            HttpServletRequest request, @PathVariable("server_id") String serverId) {
        mcpService.unregisterMcp(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{server_id}/tools")
    public McpServerToolListResponse listServerTools(
            HttpServletRequest request,
            @PathVariable("server_id") String serverId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        return mcpService.listServerTools(AuthPrecheckFilter.requireAuth(request, "authentication_required"), serverId, page, pageSize);
    }

}
