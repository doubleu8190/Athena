package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/tool/service"
)

type batchToolApprovalRequest struct {
	ToolIDs          []string `json:"tool_ids" binding:"required"`
	RequiresApproval bool     `json:"requires_approval"`
}

// RegisterToolRoutes 注册工具目录与治理路由。
func RegisterToolRoutes(r gin.IRouter, mgr *tool.ToolManager) {
	noStore := func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		c.Next()
	}

	// 公共工具目录
	pt := r.Group("/api/v1/tools", noStore)
	pt.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if page < 1 {
			page = 1
		}
		if pageSize < 1 || pageSize > 100 {
			pageSize = 20
		}
		items, total, err := mgr.ListPublicTools(c.Request.Context(), authCtx.User.ID, (page-1)*pageSize, pageSize)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "total": total, "page": page, "page_size": pageSize})
	})

	// 管理员工具治理（静态 batch-approval 必须注册在 /:tool_id 之前）
	at := r.Group("/api/v1/admin/tools", noStore)
	at.GET("", func(c *gin.Context) {
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if page < 1 {
			page = 1
		}
		if pageSize < 1 || pageSize > 100 {
			pageSize = 20
		}
		items, total, err := mgr.ListAdminTools(c.Request.Context(), (page-1)*pageSize, pageSize)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "total": total, "page": page, "page_size": pageSize})
	})

	at.PATCH("/batch-approval", func(c *gin.Context) {
		var req batchToolApprovalRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "mcp_request_invalid")
			return
		}
		items, err := mgr.BatchUpdateToolApproval(c.Request.Context(), req.ToolIDs, req.RequiresApproval)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"updated_count": len(items), "items": items})
	})

	at.GET("/:tool_id", func(c *gin.Context) {
		res, err := mgr.GetAdminTool(c.Request.Context(), c.Param("tool_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	at.PATCH("/:tool_id", func(c *gin.Context) {
		var raw map[string]any
		if err := c.ShouldBindJSON(&raw); err != nil || len(raw) == 0 {
			web.WriteSafeValidationError(c, "mcp_request_invalid")
			return
		}
		var patch tool.ToolMetadataPatch
		if v, ok := raw["requires_approval"]; ok {
			b, ok := v.(bool)
			if !ok {
				web.WriteSafeValidationError(c, "mcp_request_invalid")
				return
			}
			patch.RequiresApproval = &b
		}
		if v, ok := raw["display_name"]; ok {
			patch.DisplayNameSet = true
			if v != nil {
				s, ok := v.(string)
				if !ok {
					web.WriteSafeValidationError(c, "mcp_request_invalid")
					return
				}
				patch.DisplayName = &s
			}
		}
		if v, ok := raw["approval_summary_template"]; ok {
			patch.ApprovalSummaryTemplateSet = true
			if v != nil {
				s, ok := v.(string)
				if !ok {
					web.WriteSafeValidationError(c, "mcp_request_invalid")
					return
				}
				patch.ApprovalSummaryTemplate = &s
			}
		}
		if v, ok := raw["parameter_labels"]; ok {
			patch.ParameterLabelsSet = true
			m := map[string]string{}
			if mm, ok := v.(map[string]any); ok {
				for pk, pv := range mm {
					if ps, ok := pv.(string); ok {
						m[pk] = ps
					}
				}
			}
			patch.ParameterLabels = m
		}
		if v, ok := raw["result_labels"]; ok {
			patch.ResultLabelsSet = true
			m := map[string]string{}
			if mm, ok := v.(map[string]any); ok {
				for pk, pv := range mm {
					if ps, ok := pv.(string); ok {
						m[pk] = ps
					}
				}
			}
			patch.ResultLabels = m
		}

		res, err := mgr.UpdateToolPolicy(c.Request.Context(), c.Param("tool_id"), patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})
}
