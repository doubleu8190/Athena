package controller

import (
	"net/http"
	"strconv"

	orgmodel "athena-golang/src/org/model"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// OrgController 超级管理员专属组织树、用户角色分权与飞书通讯录同步 HTTP 接口（/api/v1/admin/org）。
type OrgController struct {
	orgService *orgservice.OrgService
}

func NewOrgController(orgService *orgservice.OrgService) *OrgController {
	return &OrgController{orgService: orgService}
}

func (ctl *OrgController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/admin/org/departments", ctl.ListDepartments)
	r.GET("/api/v1/admin/org/users", ctl.ListUsers)
	r.PUT("/api/v1/admin/org/users/:user_id/role", ctl.UpdateUserRole)
	r.PUT("/api/v1/admin/org/users/:user_id/status", ctl.UpdateUserStatus)
	r.POST("/api/v1/admin/org/sync", ctl.SyncFromFeishu)
}

func (ctl *OrgController) ListDepartments(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	includeArchived, _ := strconv.ParseBool(c.DefaultQuery("include_archived", "false"))
	body, err := ctl.orgService.ListDepartments(actor, includeArchived)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, body)
}

func (ctl *OrgController) ListUsers(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	includeSub, _ := strconv.ParseBool(c.DefaultQuery("include_subdepartments", "true"))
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
	body, err := ctl.orgService.ListUsers(
		actor,
		c.Query("department_id"),
		includeSub,
		c.Query("role"),
		c.Query("status"),
		c.Query("q"),
		page,
		pageSize,
	)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, body)
}

func (ctl *OrgController) UpdateUserRole(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	userID := c.Param("user_id")
	if len(userID) < 1 || len(userID) > 128 {
		web.WriteRequestInvalid(c)
		return
	}
	var body orgmodel.UpdateUserRoleRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	updated, err := ctl.orgService.UpdateUserRole(actor, userID, body.Role, body.ManagedDepartments)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, updated)
}

func (ctl *OrgController) UpdateUserStatus(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	userID := c.Param("user_id")
	if len(userID) < 1 || len(userID) > 128 {
		web.WriteRequestInvalid(c)
		return
	}
	var body orgmodel.UpdateUserStatusRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	updated, err := ctl.orgService.UpdateUserStatus(actor, userID, body.Status)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, updated)
}

func (ctl *OrgController) SyncFromFeishu(c *gin.Context) {
	actor, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	summary, err := ctl.orgService.SyncFromFeishu(actor)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, summary)
}
