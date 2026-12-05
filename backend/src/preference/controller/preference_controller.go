package controller

import (
	"net/http"

	prefmodel "athena-golang/src/preference/model"
	prefservice "athena-golang/src/preference/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// PreferenceController 个人工作偏好与显式记忆 HTTP REST 接口（/api/v1/me）。
type PreferenceController struct {
	service *prefservice.PreferenceService
}

func NewPreferenceController(service *prefservice.PreferenceService) *PreferenceController {
	return &PreferenceController{service: service}
}

func (ctl *PreferenceController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/me/preferences", ctl.GetPreferences)
	r.PUT("/api/v1/me/preferences", ctl.UpdatePreferences)
	r.GET("/api/v1/me/memories", ctl.ListMemories)
	r.POST("/api/v1/me/memories", ctl.CreateMemory)
	r.PATCH("/api/v1/me/memories/:memory_id", ctl.UpdateMemory)
	r.DELETE("/api/v1/me/memories/:memory_id", ctl.DeleteMemory)
}

func (ctl *PreferenceController) GetPreferences(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetPreferences(auth.User.ID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *PreferenceController) UpdatePreferences(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body prefmodel.UpdateUserWorkProfileRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.UpdatePreferences(auth.User.ID, body.CustomInstructions, body.MemoryEnabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *PreferenceController) ListMemories(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListMemories(auth.User.ID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *PreferenceController) CreateMemory(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body prefmodel.CreateUserMemoryRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.service.CreateMemory(auth.User.ID, body.Content, prefmodel.UserMemorySourceManual)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/me/memories/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *PreferenceController) UpdateMemory(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	memoryID := c.Param("memory_id")
	if len(memoryID) < 1 || len(memoryID) > 64 {
		web.WriteRequestInvalid(c)
		return
	}
	var body prefmodel.UpdateUserMemoryRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.UpdateMemory(auth.User.ID, memoryID, body.Content)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *PreferenceController) DeleteMemory(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	memoryID := c.Param("memory_id")
	if len(memoryID) < 1 || len(memoryID) > 64 {
		web.WriteRequestInvalid(c)
		return
	}
	if err := ctl.service.DeleteMemory(auth.User.ID, memoryID); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
