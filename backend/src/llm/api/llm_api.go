package api

import (
	"io"
	"net/http"

	llmmodel "athena-golang/src/llm/model"
	llmservice "athena-golang/src/llm/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// LlmAPI 模型目录、管理员模型配置版本及上下文压缩策略 HTTP 控制器（9 个端点）。
type LlmAPI struct {
	service *llmservice.ModelProfileService
}

func NewLlmAPI(service *llmservice.ModelProfileService) *LlmAPI {
	return &LlmAPI{service: service}
}

func (ctl *LlmAPI) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/admin/llm/model-profiles", ctl.ListProfiles)
	r.POST("/api/v1/admin/llm/model-profiles", ctl.CreateProfile)
	r.PUT("/api/v1/admin/llm/model-profiles/:profile_id/enabled", ctl.SetEnabled)
	r.PATCH("/api/v1/admin/llm/model-profiles/:profile_id", ctl.UpdateProfile)
	r.DELETE("/api/v1/admin/llm/model-profiles/:profile_id", ctl.DeleteProfile)
	r.PUT("/api/v1/admin/llm/model-profiles/default", ctl.SetDefault)
	r.GET("/api/v1/admin/llm/compression-policy", ctl.GetCompressionPolicy)
	r.PUT("/api/v1/admin/llm/compression-policy", ctl.SetCompressionPolicy)
	r.GET("/api/v1/models", ctl.ListUserModels)
}

func (ctl *LlmAPI) ListProfiles(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListWithDefault(actor)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) CreateProfile(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body llmmodel.ModelProfileCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.service.Create(actor, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, created)
}

func (ctl *LlmAPI) SetEnabled(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body llmmodel.ModelProfileEnabledRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.SetEnabled(actor, c.Param("profile_id"), body.Enabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) UpdateProfile(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	raw, err := io.ReadAll(io.LimitReader(c.Request.Body, 1024*1024))
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	patch, err := llmmodel.ParseModelProfileUpdatePatch(raw)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Update(actor, c.Param("profile_id"), patch)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) DeleteProfile(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.service.Delete(actor, c.Param("profile_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *LlmAPI) SetDefault(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body llmmodel.ModelProfileDefaultRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.SetDefault(actor, body.ProfileID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) GetCompressionPolicy(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetCompressionPolicy(actor)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) SetCompressionPolicy(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body llmmodel.CompressionPolicyRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.SetCompressionPolicy(actor, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *LlmAPI) ListUserModels(c *gin.Context) {
	if _, err := filter.RequireAuth(c); err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListUserCatalog()
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}
