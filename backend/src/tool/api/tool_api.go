package api

import (
	"net/http"

	"athena-golang/src/security/filter"
	toolmodel "athena-golang/src/tool/model"
	toolservice "athena-golang/src/tool/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type ToolAPI struct {
	service *toolservice.ToolGovernanceService
}

func NewToolAPI(service *toolservice.ToolGovernanceService) *ToolAPI {
	return &ToolAPI{service: service}
}

func (ctl *ToolAPI) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/admin/tools", ctl.ListAdminTools)
	r.GET("/api/v1/admin/tools/:tool_id", ctl.GetAdminTool)
	r.PATCH("/api/v1/admin/tools/:tool_id", ctl.PatchTool)
	r.PATCH("/api/v1/admin/tools/batch-approval", ctl.BatchApproval)
	r.GET("/api/v1/tools", ctl.ListPublicTools)
	r.GET("/api/v1/tools/:tool_id", ctl.GetPublicTool)
}

func (ctl *ToolAPI) ListAdminTools(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListAdminTools(actor, c.Query("server_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ToolAPI) PatchTool(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body toolmodel.ToolMetadataPatch
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.PatchToolMetadata(actor, c.Param("tool_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ToolAPI) BatchApproval(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body toolmodel.ToolBatchApprovalRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.BatchSetApproval(actor, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ToolAPI) ListPublicTools(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.ListPublicTools(auth.User.ID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, res)
}

func (ctl *ToolAPI) GetAdminTool(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetAdminTool(actor, c.Param("tool_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, res)
}

func (ctl *ToolAPI) GetPublicTool(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.GetPublicTool(auth.User.ID, c.Param("tool_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, res)
}
