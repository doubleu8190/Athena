package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"

	"github.com/gin-gonic/gin"

	"athena-golang/src/preference/service"
)

type updateWorkProfileRequest struct {
	CustomInstructions string `json:"custom_instructions"`
	MemoryEnabled      bool   `json:"memory_enabled"`
}

type memoryContentRequest struct {
	Content string `json:"content" binding:"required"`
}

// RegisterPreferenceRoutes 注册 /api/v1/me 个人偏好与显式记忆路由。
func RegisterPreferenceRoutes(r gin.IRouter, svc *preference.PreferenceService) {
	g := r.Group("/api/v1/me")

	g.GET("/preferences", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetProfile(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.PUT("/preferences", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req updateWorkProfileRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.UpdateProfile(c.Request.Context(), authCtx.User.ID, req.CustomInstructions, req.MemoryEnabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.GET("/memories", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.ListMemories(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.POST("/memories", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req memoryContentRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.CreateMemory(c.Request.Context(), authCtx.User.ID, req.Content, "manual")
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Location", "/api/v1/me/memories/"+res.ID)
		c.JSON(http.StatusCreated, res)
	})

	g.PATCH("/memories/:memory_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req memoryContentRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.UpdateMemory(c.Request.Context(), authCtx.User.ID, c.Param("memory_id"), req.Content)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.DELETE("/memories/:memory_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		if err := svc.DeleteMemory(c.Request.Context(), authCtx.User.ID, c.Param("memory_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})
}
