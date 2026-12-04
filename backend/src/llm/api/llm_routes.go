package api

import (
	web "athena-golang/src/web"
	"net/http"

	"github.com/gin-gonic/gin"

	"athena-golang/src/llm/service"
)

type setEnabledRequest struct {
	Enabled bool `json:"enabled"`
}

type setDefaultModelRequest struct {
	ProfileID string `json:"profile_id" binding:"required"`
}

// RegisterLLMRoutes 注册模型目录与压缩策略路由。
func RegisterLLMRoutes(r gin.IRouter, svc *llm.ModelProfileService) {
	adminProfiles := r.Group("/api/v1/admin/llm/model-profiles")

	adminProfiles.GET("", func(c *gin.Context) {
		items, defID, err := svc.ListWithDefault(c.Request.Context())
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{
			"items":              items,
			"default_profile_id": defID,
		})
	})

	adminProfiles.POST("", func(c *gin.Context) {
		var req llm.CreateProfileInput
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "llm_model_profile_invalid")
			return
		}
		res, err := svc.Create(c.Request.Context(), req)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	adminProfiles.PUT("/:profile_id/enabled", func(c *gin.Context) {
		var req setEnabledRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "llm_model_profile_invalid")
			return
		}
		res, err := svc.SetEnabled(c.Request.Context(), c.Param("profile_id"), req.Enabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	adminProfiles.PATCH("/:profile_id", func(c *gin.Context) {
		var patch map[string]any
		if err := c.ShouldBindJSON(&patch); err != nil {
			web.WriteSafeValidationError(c, "llm_model_profile_invalid")
			return
		}
		res, err := svc.Update(c.Request.Context(), c.Param("profile_id"), patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	adminProfiles.DELETE("/:profile_id", func(c *gin.Context) {
		if err := svc.Delete(c.Request.Context(), c.Param("profile_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	adminProfiles.PUT("/default", func(c *gin.Context) {
		var req setDefaultModelRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "llm_model_profile_invalid")
			return
		}
		res, err := svc.SetDefault(c.Request.Context(), req.ProfileID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	adminPolicy := r.Group("/api/v1/admin/llm/compression-policy")
	adminPolicy.GET("", func(c *gin.Context) {
		res, err := svc.GetCompressionPolicy(c.Request.Context())
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	adminPolicy.PUT("", func(c *gin.Context) {
		var req llm.CompressionPolicyInput
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "llm_compression_policy_invalid")
			return
		}
		res, err := svc.SetCompressionPolicy(c.Request.Context(), req)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	r.GET("/api/v1/models", func(c *gin.Context) {
		items, defID, err := svc.ListUserCatalog(c.Request.Context())
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{
			"items":            items,
			"default_model_id": defID,
		})
	})
}
