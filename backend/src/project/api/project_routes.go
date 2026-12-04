package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/project/service"
)

type projectCreateRequest struct {
	Name            string   `json:"name" binding:"required"`
	Description     *string  `json:"description"`
	Instructions    *string  `json:"instructions"`
	DefaultSkillIDs []string `json:"default_skill_ids"`
}

func RegisterProjectRoutes(r gin.IRouter, projSvc *project.ProjectService) {
	if projSvc != nil {
		pg := r.Group("/api/v1/projects")
		pg.POST("", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			var req projectCreateRequest
			if err := c.ShouldBindJSON(&req); err != nil {
				web.WriteSafeValidationError(c, "request_invalid")
				return
			}
			res, err := projSvc.Create(c.Request.Context(), authCtx.User.ID, req.Name, req.Description, req.Instructions, req.DefaultSkillIDs)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.Header("Location", "/api/v1/projects/"+res.ID)
			c.JSON(http.StatusCreated, res)
		})

		pg.GET("", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
			pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
			res, err := projSvc.List(c.Request.Context(), authCtx.User.ID, page, pageSize)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		pg.GET("/:project_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			res, err := projSvc.Get(c.Request.Context(), authCtx.User.ID, c.Param("project_id"))
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		pg.PATCH("/:project_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			var patch map[string]any
			if err := c.ShouldBindJSON(&patch); err != nil {
				web.WriteSafeValidationError(c, "request_invalid")
				return
			}
			res, err := projSvc.Update(c.Request.Context(), authCtx.User.ID, c.Param("project_id"), patch)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		pg.DELETE("/:project_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			detach := c.Query("detach_sessions") == "true"
			if err := projSvc.Delete(c.Request.Context(), authCtx.User.ID, c.Param("project_id"), detach); err != nil {
				web.WriteError(c, err)
				return
			}
			c.Status(http.StatusNoContent)
		})
	}
}
