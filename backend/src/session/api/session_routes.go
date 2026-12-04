package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/session/service"
)

type sessionCreateRequest struct {
	Title     *string `json:"title"`
	ProjectID *string `json:"project_id"`
}

func RegisterSessionRoutes(r gin.IRouter, sessSvc *session.SessionService) {
	if sessSvc != nil {
		sg := r.Group("/api/v1/sessions")
		sg.POST("", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			var req sessionCreateRequest
			if err := c.ShouldBindJSON(&req); err != nil {
				web.WriteSafeValidationError(c, "request_invalid")
				return
			}
			res, err := sessSvc.Create(c.Request.Context(), authCtx.User.ID, req.Title, req.ProjectID)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.Header("Location", "/api/v1/sessions/"+res.ID)
			c.JSON(http.StatusCreated, res)
		})

		sg.GET("", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
			pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
			unbound := c.Query("unbound") == "true"
			res, err := sessSvc.List(c.Request.Context(), authCtx.User.ID, page, pageSize, c.Query("project_id"), unbound, c.Query("q"))
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		sg.GET("/:session_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			res, err := sessSvc.Get(c.Request.Context(), authCtx.User.ID, c.Param("session_id"))
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		sg.PATCH("/:session_id", func(c *gin.Context) {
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
			res, err := sessSvc.Update(c.Request.Context(), authCtx.User.ID, c.Param("session_id"), patch)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})

		sg.DELETE("/:session_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			if err := sessSvc.Delete(c.Request.Context(), authCtx.User.ID, c.Param("session_id")); err != nil {
				web.WriteError(c, err)
				return
			}
			c.Status(http.StatusNoContent)
		})
	}
}
