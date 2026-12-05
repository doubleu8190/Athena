package controller

import (
	"net/http"
	"strconv"

	mcpmodel "athena-golang/src/mcp/model"
	mcpservice "athena-golang/src/mcp/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type McpController struct {
	service *mcpservice.McpService
}

func NewMcpController(service *mcpservice.McpService) *McpController {
	return &McpController{service: service}
}

func (ctl *McpController) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/admin/mcp/servers", ctl.RegisterServer)
	r.GET("/api/v1/admin/mcp/servers", ctl.ListServers)
	r.GET("/api/v1/admin/mcp/servers/:server_id", ctl.GetServer)
	r.PUT("/api/v1/admin/mcp/servers/:server_id", ctl.UpdateServer)
	r.PATCH("/api/v1/admin/mcp/servers/:server_id", ctl.UpdateServer)
	r.PUT("/api/v1/admin/mcp/servers/:server_id/enabled", ctl.SetEnabled)
	r.POST("/api/v1/admin/mcp/servers/:server_id/rediscover", ctl.Rediscover)
	r.DELETE("/api/v1/admin/mcp/servers/:server_id", ctl.DeleteServer)
	r.GET("/api/v1/admin/mcp/servers/:server_id/tools", ctl.ListServerTools)
}

func (ctl *McpController) RegisterServer(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body mcpmodel.McpServerCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.service.RegisterMcp(c.Request.Context(), actor, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/admin/mcp/servers/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *McpController) ListServers(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var enabled *bool
	if raw := c.Query("enabled"); raw != "" {
		b, err := strconv.ParseBool(raw)
		if err != nil {
			web.WriteRequestInvalid(c)
			return
		}
		enabled = &b
	}
	res, err := ctl.service.ListServers(actor, enabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *McpController) GetServer(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetServer(actor, c.Param("server_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *McpController) UpdateServer(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body mcpmodel.McpServerUpdateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.UpdateServer(c.Request.Context(), actor, c.Param("server_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *McpController) SetEnabled(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body mcpmodel.McpServerEnabledRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.SetEnabled(actor, c.Param("server_id"), body.Enabled)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *McpController) Rediscover(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Rediscover(c.Request.Context(), actor, c.Param("server_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *McpController) DeleteServer(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.service.DeleteServer(actor, c.Param("server_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *McpController) ListServerTools(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	items, err := ctl.service.ListServerTools(actor, c.Param("server_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"items": items})
}
