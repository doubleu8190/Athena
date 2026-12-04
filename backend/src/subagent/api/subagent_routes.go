package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/subagent/service"
)

// RegisterSubagentRoutes 注册 /api/v1/admin/subagents 路由。
func RegisterSubagentRoutes(r gin.IRouter, svc *subagent.SubagentService) {
	noStore := func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		c.Next()
	}

	g := r.Group("/api/v1/admin/subagents", noStore)
	g.GET("", func(c *gin.Context) {
		offset, _ := strconv.Atoi(c.DefaultQuery("offset", "0"))
		limit, _ := strconv.Atoi(c.DefaultQuery("limit", "20"))
		var enabled *bool
		if raw := c.Query("enabled"); raw != "" {
			b := raw == "true"
			enabled = &b
		}
		items, total, err := svc.ListSubagents(c.Request.Context(), offset, limit, enabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "total": total, "offset": offset, "limit": limit})
	})

	// 静态路由必须在 /:subagent_id 之前注册
	g.GET("/available-tools", func(c *gin.Context) {
		groups, err := svc.ListAvailableTools(c.Request.Context())
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"groups": groups})
	})

	g.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req subagent.CreateSubagentInput
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "subagent_invalid")
			return
		}
		res, err := svc.CreateSubagent(c.Request.Context(), authCtx.User.ID, req)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	g.GET("/:subagent_id", func(c *gin.Context) {
		res, err := svc.GetSubagent(c.Request.Context(), c.Param("subagent_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.PATCH("/:subagent_id", func(c *gin.Context) {
		var patch map[string]any
		if err := c.ShouldBindJSON(&patch); err != nil {
			web.WriteSafeValidationError(c, "subagent_invalid")
			return
		}
		res, err := svc.UpdateSubagent(c.Request.Context(), c.Param("subagent_id"), patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.PUT("/:subagent_id/enabled", func(c *gin.Context) {
		var req struct {
			Enabled bool `json:"enabled"`
		}
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "subagent_invalid")
			return
		}
		res, err := svc.SetEnabled(c.Request.Context(), c.Param("subagent_id"), req.Enabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.DELETE("/:subagent_id", func(c *gin.Context) {
		if err := svc.DeleteSubagent(c.Request.Context(), c.Param("subagent_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})
}
