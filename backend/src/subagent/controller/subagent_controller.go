package controller

import (
	"net/http"
	"strconv"

	"athena-golang/src/security/filter"
	submodel "athena-golang/src/subagent/model"
	subservice "athena-golang/src/subagent/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type SubagentController struct {
	service *subservice.SubagentService
}

func NewSubagentController(service *subservice.SubagentService) *SubagentController {
	return &SubagentController{service: service}
}

func (ctl *SubagentController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/admin/subagents", ctl.ListSubagents)
	r.GET("/api/v1/admin/subagents/available-tools", ctl.ListAvailableTools)
	r.POST("/api/v1/admin/subagents", ctl.CreateSubagent)
	r.GET("/api/v1/admin/subagents/:subagent_id", ctl.GetSubagent)
	r.PATCH("/api/v1/admin/subagents/:subagent_id", ctl.UpdateSubagent)
	r.PUT("/api/v1/admin/subagents/:subagent_id/enabled", ctl.SetEnabled)
	r.DELETE("/api/v1/admin/subagents/:subagent_id", ctl.DeleteSubagent)
}

func (ctl *SubagentController) ListSubagents(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	offset, _ := strconv.Atoi(c.DefaultQuery("offset", "0"))
	limit, _ := strconv.Atoi(c.DefaultQuery("limit", "20"))
	var enabled *bool
	if raw := c.Query("enabled"); raw != "" {
		b, err := strconv.ParseBool(raw)
		if err != nil {
			web.WriteRequestInvalid(c)
			return
		}
		enabled = &b
	}
	res, err := ctl.service.ListSubagents(actor, offset, limit, enabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SubagentController) ListAvailableTools(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListAvailableTools(actor)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SubagentController) CreateSubagent(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body submodel.SubagentCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.service.CreateSubagent(actor, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/admin/subagents/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *SubagentController) GetSubagent(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetSubagent(actor, c.Param("subagent_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SubagentController) UpdateSubagent(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body submodel.SubagentUpdateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.UpdateSubagent(actor, c.Param("subagent_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SubagentController) SetEnabled(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body submodel.SubagentEnabledRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.SetSubagentEnabled(actor, c.Param("subagent_id"), body.Enabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SubagentController) DeleteSubagent(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.service.DeleteSubagent(actor, c.Param("subagent_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
