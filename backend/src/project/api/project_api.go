package api

import (
	"io"
	"net/http"
	"strconv"

	projmodel "athena-golang/src/project/model"
	projservice "athena-golang/src/project/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type ProjectAPI struct {
	service *projservice.ProjectService
}

func NewProjectAPI(service *projservice.ProjectService) *ProjectAPI {
	return &ProjectAPI{service: service}
}

func (ctl *ProjectAPI) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/projects", ctl.CreateProject)
	r.GET("/api/v1/projects", ctl.ListProjects)
	r.GET("/api/v1/projects/:project_id", ctl.GetProject)
	r.PATCH("/api/v1/projects/:project_id", ctl.UpdateProject)
	r.DELETE("/api/v1/projects/:project_id", ctl.DeleteProject)
}

func (ctl *ProjectAPI) CreateProject(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body projmodel.ProjectCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.service.Create(auth.User.ID, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/projects/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *ProjectAPI) ListProjects(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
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
	res, err := ctl.service.List(auth.User.ID, page, pageSize)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ProjectAPI) GetProject(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Get(auth.User.ID, c.Param("project_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ProjectAPI) UpdateProject(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	raw, err := io.ReadAll(io.LimitReader(c.Request.Body, 1024*1024))
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	req, err := projmodel.ParseProjectUpdateRequest(raw)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Update(auth.User.ID, c.Param("project_id"), req)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ProjectAPI) DeleteProject(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	detach, _ := strconv.ParseBool(c.DefaultQuery("detach_sessions", "false"))
	if err := ctl.service.Delete(auth.User.ID, c.Param("project_id"), detach); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
