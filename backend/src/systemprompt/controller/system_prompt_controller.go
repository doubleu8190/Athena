package controller

import (
	"net/http"
	"strconv"

	"athena-golang/src/security/filter"
	spmodel "athena-golang/src/systemprompt/model"
	spservice "athena-golang/src/systemprompt/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// SystemPromptController 管理员系统提示词版本管理 HTTP REST 接口（/api/v1/admin/system-prompts）。
type SystemPromptController struct {
	service *spservice.SystemPromptService
}

func NewSystemPromptController(service *spservice.SystemPromptService) *SystemPromptController {
	return &SystemPromptController{service: service}
}

func (ctl *SystemPromptController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/admin/system-prompts/:kind", ctl.GetCurrent)
	r.GET("/api/v1/admin/system-prompts/:kind/versions", ctl.ListVersions)
	r.GET("/api/v1/admin/system-prompts/:kind/versions/:version_id", ctl.GetVersion)
	r.POST("/api/v1/admin/system-prompts/:kind/versions", ctl.SaveVersion)
	r.POST("/api/v1/admin/system-prompts/:kind/restore", ctl.RestoreVersion)
}

func (ctl *SystemPromptController) GetCurrent(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetCurrent(actor, c.Param("kind"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SystemPromptController) ListVersions(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	page, err := strconv.Atoi(c.DefaultQuery("page", "1"))
	if err != nil || page < 1 {
		web.WriteRequestInvalid(c)
		return
	}
	pageSize, err := strconv.Atoi(c.DefaultQuery("page_size", "20"))
	if err != nil || pageSize < 1 || pageSize > 100 {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.ListVersions(actor, c.Param("kind"), page, pageSize)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SystemPromptController) GetVersion(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetVersion(actor, c.Param("kind"), c.Param("version_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SystemPromptController) SaveVersion(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body spmodel.SystemPromptSaveRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.Save(actor, c.Param("kind"), body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SystemPromptController) RestoreVersion(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body spmodel.SystemPromptRestoreRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.Restore(actor, c.Param("kind"), body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}
