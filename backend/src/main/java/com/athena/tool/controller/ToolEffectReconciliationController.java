package com.athena.tool.controller;

import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationItemResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationListResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationResolveRequest;
import com.athena.tool.service.ToolEffectReconciliationService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 工具副作用对账 HTTP 控制器，面向会话所有者提供待对账记录查询与处置接口。 */
@RestController
@RequestMapping("/api/v1/tool-effect-reconciliations")
@Validated
public class ToolEffectReconciliationController {

    private final ToolEffectReconciliationService reconciliationService;

    public ToolEffectReconciliationController(
            ToolEffectReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    /**
     * 查询当前用户待对账的工具副作用记录。
     *
     * @param limit 返回条数上限
     * @return 待对账记录列表
     */
    @GetMapping
    public ResponseEntity<ToolEffectReconciliationListResponse> listPending(
            HttpServletRequest request,
            @RequestParam(name = "limit", defaultValue = "50") @Min(1) @Max(100) int limit) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        ToolEffectReconciliationListResponse response =
                reconciliationService.listPending(auth.user().id(), limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    /**
     * 提交单条工具副作用记录的对账结论。
     *
     * @param idempotencyKey 账本幂等键
     * @param body 对账结论请求
     * @return 更新后的对账记录
     */
    @PostMapping("/{idempotency_key}/resolve")
    public ResponseEntity<ToolEffectReconciliationItemResponse> resolve(
            HttpServletRequest request,
            @PathVariable("idempotency_key") @Size(min = 1, max = 128) String idempotencyKey,
            @Valid @RequestBody ToolEffectReconciliationResolveRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        ToolEffectReconciliationItemResponse response =
                reconciliationService.resolve(auth.user().id(), idempotencyKey, body);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
