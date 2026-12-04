package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/access/service"
	"athena-golang/src/mcp/client"
	"athena-golang/src/tool/service"
)

type registerMCPRequest struct {
	Name              string                        `json:"name" binding:"required"`
	Transport         string                        `json:"transport" binding:"required"`
	URL               string                        `json:"url"`
	Headers           map[string]string             `json:"headers"`
	Command           string                        `json:"command"`
	Args              []string                      `json:"args"`
	Cwd               string                        `json:"cwd"`
	Secrets           map[string]string             `json:"secrets"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
}

type patchMCPRequest struct {
	ExpectedConfigVersion int                           `json:"expected_config_version" binding:"required"`
	Name                  *string                       `json:"name"`
	Config                map[string]any                `json:"config"`
	SecretsUpsert         map[string]string             `json:"secrets_upsert"`
	SecretsRemove         []string                      `json:"secrets_remove"`
	VisibilityScope       *string                       `json:"visibility_scope"`
	OwnerDepartmentID     *string                       `json:"owner_department_id"`
	VisibilityGrants      []access.VisibilityGrantInput `json:"visibility_grants"`
	Enabled               *bool                         `json:"enabled"`
	Rediscover            bool                          `json:"rediscover"`
}

type mcpEnabledRequest struct {
	Enabled               bool `json:"enabled"`
	ExpectedConfigVersion *int `json:"expected_config_version"`
}

// RegisterMCPRoutes 注册 /api/v1/admin/mcp/servers、/api/v1/tools 与 /api/v1/admin/tools。
func RegisterMCPRoutes(r gin.IRouter, mgr *tool.ToolManager) {
	noStore := func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		c.Next()
	}

	mg := r.Group("/api/v1/admin/mcp/servers", noStore)
	mg.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req registerMCPRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "mcp_request_invalid")
			return
		}
		res, err := mgr.RegisterMCP(c.Request.Context(), authCtx.User.ID, tool.RegisterMCPInput{
			Name:      req.Name,
			Transport: req.Transport,
			Config: mcp.ServerConfig{
				URL:     req.URL,
				Headers: req.Headers,
				Command: req.Command,
				Args:    req.Args,
				Cwd:     req.Cwd,
			},
			Secrets:           req.Secrets,
			VisibilityScope:   access.VisibilityScope(req.VisibilityScope),
			OwnerDepartmentID: req.OwnerDepartmentID,
			VisibilityGrants:  req.VisibilityGrants,
		})
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Location", "/api/v1/admin/mcp/servers/"+res.ID)
		c.JSON(http.StatusCreated, res)
	})

	mg.GET("", func(c *gin.Context) {
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if page < 1 {
			page = 1
		}
		if pageSize < 1 || pageSize > 100 {
			pageSize = 20
		}
		items, total, err := mgr.ListMCPServers(c.Request.Context(), (page-1)*pageSize, pageSize)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "total": total, "page": page, "page_size": pageSize})
	})

	mg.GET("/:server_id", func(c *gin.Context) {
		res, err := mgr.GetMCPServer(c.Request.Context(), c.Param("server_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	mg.PATCH("/:server_id", func(c *gin.Context) {
		var req patchMCPRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "mcp_request_invalid")
			return
		}
		var scopePtr *access.VisibilityScope
		if req.VisibilityScope != nil {
			sc := access.VisibilityScope(*req.VisibilityScope)
			scopePtr = &sc
		}
		res, err := mgr.PatchMCP(c.Request.Context(), c.Param("server_id"), tool.PatchMCPInput{
			ExpectedConfigVersion: req.ExpectedConfigVersion,
			Name:                  req.Name,
			ConfigPatch:           req.Config,
			SecretsUpsert:         req.SecretsUpsert,
			SecretsRemove:         req.SecretsRemove,
			VisibilityScope:       scopePtr,
			OwnerDepartmentID:     req.OwnerDepartmentID,
			OwnerDepartmentSet:    req.OwnerDepartmentID != nil,
			VisibilityGrants:      req.VisibilityGrants,
			VisibilityGrantsSet:   req.VisibilityGrants != nil,
			Enabled:               req.Enabled,
			Rediscover:            req.Rediscover,
		})
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	mg.PUT("/:server_id/enabled", func(c *gin.Context) {
		var req mcpEnabledRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "mcp_request_invalid")
			return
		}
		res, err := mgr.SetMCPEnabled(c.Request.Context(), c.Param("server_id"), req.Enabled, req.ExpectedConfigVersion)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	mg.POST("/:server_id/rediscover", func(c *gin.Context) {
		res, err := mgr.RediscoverMCP(c.Request.Context(), c.Param("server_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	mg.DELETE("/:server_id", func(c *gin.Context) {
		if err := mgr.UnregisterMCP(c.Request.Context(), c.Param("server_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	mg.GET("/:server_id/tools", func(c *gin.Context) {
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if page < 1 {
			page = 1
		}
		if pageSize < 1 || pageSize > 100 {
			pageSize = 20
		}
		items, total, err := mgr.ListServerTools(c.Request.Context(), c.Param("server_id"), (page-1)*pageSize, pageSize)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "total": total, "page": page, "page_size": pageSize})
	})

}
