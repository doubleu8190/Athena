package api

import (
	orgentity "athena-golang/src/org/entity"
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"
	"time"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
	"athena-golang/src/org/service"
)

type departmentResponse struct {
	ID         string     `json:"id"`
	ExternalID string     `json:"external_id"`
	ParentID   *string    `json:"parent_id"`
	Name       string     `json:"name"`
	Path       string     `json:"path"`
	OrderIndex int        `json:"order_index"`
	Status     string     `json:"status"`
	SyncedAt   *time.Time `json:"synced_at"`
	CreatedAt  time.Time  `json:"created_at"`
	UpdatedAt  time.Time  `json:"updated_at"`
}

type orgUserResponse struct {
	ID                   string                     `json:"id"`
	Email                *string                    `json:"email"`
	DisplayName          *string                    `json:"display_name"`
	Role                 string                     `json:"role"`
	Status               string                     `json:"status"`
	AuthProvider         string                     `json:"auth_provider"`
	EmployeeNo           *string                    `json:"employee_no"`
	JobTitle             *string                    `json:"job_title"`
	AvatarURL            *string                    `json:"avatar_url"`
	LastSyncedAt         *time.Time                 `json:"last_synced_at"`
	CreatedAt            time.Time                  `json:"created_at"`
	UpdatedAt            time.Time                  `json:"updated_at"`
	Departments          []auth.UserDepartmentItem  `json:"departments"`
	ManagedDepartments   []org.DeptAdminScopeDetail `json:"managed_departments"`
	ManagedDepartmentIDs []string                   `json:"managed_department_ids"`
}

type updateUserRoleRequest struct {
	Role               string                    `json:"role" binding:"required"`
	ManagedDepartments []org.DeptAdminScopeInput `json:"managed_departments"`
}

type updateUserStatusRequest struct {
	Status string `json:"status" binding:"required"`
}

func toDepartmentResponse(d orgentity.Department) departmentResponse {
	return departmentResponse{
		ID:         d.ID,
		ExternalID: d.ExternalID,
		ParentID:   d.ParentID,
		Name:       d.Name,
		Path:       d.Path,
		OrderIndex: d.OrderIndex,
		Status:     d.Status,
		SyncedAt:   d.SyncedAt,
		CreatedAt:  d.CreatedAt,
		UpdatedAt:  d.UpdatedAt,
	}
}

func toOrgUserResponse(u org.OrgUserDetail) orgUserResponse {
	return orgUserResponse{
		ID:                   u.User.ID,
		Email:                u.User.Email,
		DisplayName:          u.User.DisplayName,
		Role:                 u.User.Role,
		Status:               u.User.Status,
		AuthProvider:         u.User.AuthProvider,
		EmployeeNo:           u.User.EmployeeNo,
		JobTitle:             u.User.JobTitle,
		AvatarURL:            u.User.AvatarURL,
		LastSyncedAt:         u.User.LastSyncedAt,
		CreatedAt:            u.User.CreatedAt,
		UpdatedAt:            u.User.UpdatedAt,
		Departments:          u.Departments,
		ManagedDepartments:   u.ManagedDepartments,
		ManagedDepartmentIDs: u.ManagedDepartmentIDs,
	}
}

// RegisterOrgAdminRoutes 注册 /api/v1/admin/org 全部路由。
func RegisterOrgAdminRoutes(r gin.IRouter, svc *org.OrgService) {
	g := r.Group("/api/v1/admin/org")

	g.GET("/departments", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		includeArchived := c.Query("include_archived") == "true"
		depts, err := svc.ListDepartments(c.Request.Context(), *authCtx, includeArchived)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		items := make([]departmentResponse, 0, len(depts))
		for _, d := range depts {
			items = append(items, toDepartmentResponse(d))
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, gin.H{"items": items})
	})

	g.GET("/users", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		includeSub := c.DefaultQuery("include_subdepartments", "true") != "false"

		res, err := svc.ListUsers(c.Request.Context(), *authCtx, org.OrgUserFilter{
			DepartmentID:          c.Query("department_id"),
			IncludeSubdepartments: includeSub,
			Role:                  c.Query("role"),
			Status:                c.Query("status"),
			Query:                 c.Query("q"),
			Page:                  page,
			PageSize:              pageSize,
		})
		if err != nil {
			web.WriteError(c, err)
			return
		}
		items := make([]orgUserResponse, 0, len(res.Items))
		for _, u := range res.Items {
			items = append(items, toOrgUserResponse(u))
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, gin.H{
			"items":     items,
			"total":     res.Total,
			"page":      res.Page,
			"page_size": res.PageSize,
		})
	})

	g.PUT("/users/:user_id/role", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req updateUserRoleRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		updated, err := svc.UpdateUserRole(c.Request.Context(), *authCtx, c.Param("user_id"), req.Role, req.ManagedDepartments)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, toOrgUserResponse(*updated))
	})

	g.PUT("/users/:user_id/status", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req updateUserStatusRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		updated, err := svc.UpdateUserStatus(c.Request.Context(), *authCtx, c.Param("user_id"), req.Status)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, toOrgUserResponse(*updated))
	})

	g.POST("/sync", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		summary, err := svc.SyncFeishuOrg(c.Request.Context(), authCtx)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, summary)
	})
}
