package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/systemprompt/service"
)

type systemPromptSaveRequest struct {
	Content                  string `json:"content" binding:"required"`
	ExpectedCurrentVersionID string `json:"expected_current_version_id"`
}

type systemPromptRestoreRequest struct {
	SourceVersionID          string `json:"source_version_id" binding:"required"`
	ExpectedCurrentVersionID string `json:"expected_current_version_id"`
}

// RegisterSystemPromptRoutes 注册 /api/v1/admin/system-prompts 路由。
func RegisterSystemPromptRoutes(r gin.IRouter, svc *systemprompt.SystemPromptService) {
	g := r.Group("/api/v1/admin/system-prompts")

	g.GET("/:kind", func(c *gin.Context) {
		res, err := svc.GetCurrent(c.Request.Context(), c.Param("kind"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.GET("/:kind/versions", func(c *gin.Context) {
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		res, err := svc.ListVersions(c.Request.Context(), c.Param("kind"), page, pageSize)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.GET("/:kind/versions/:version_id", func(c *gin.Context) {
		res, err := svc.GetVersion(c.Request.Context(), c.Param("kind"), c.Param("version_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.POST("/:kind/versions", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req systemPromptSaveRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.Save(c.Request.Context(), authCtx.User.ID, c.Param("kind"), req.Content, req.ExpectedCurrentVersionID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.POST("/:kind/restore", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req systemPromptRestoreRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.Restore(c.Request.Context(), authCtx.User.ID, c.Param("kind"), req.SourceVersionID, req.ExpectedCurrentVersionID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})
}
