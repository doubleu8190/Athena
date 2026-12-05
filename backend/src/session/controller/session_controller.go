package controller

import (
	"io"
	"net/http"
	"strconv"

	"athena-golang/src/security/filter"
	sessmodel "athena-golang/src/session/model"
	sessservice "athena-golang/src/session/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type SessionController struct {
	service *sessservice.SessionService
}

func NewSessionController(service *sessservice.SessionService) *SessionController {
	return &SessionController{service: service}
}

func (ctl *SessionController) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/sessions", ctl.CreateSession)
	r.GET("/api/v1/sessions", ctl.ListSessions)
	r.GET("/api/v1/sessions/:session_id", ctl.GetSession)
	r.PATCH("/api/v1/sessions/:session_id", ctl.UpdateSession)
	r.DELETE("/api/v1/sessions/:session_id", ctl.DeleteSession)
}

func (ctl *SessionController) CreateSession(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body *sessmodel.SessionCreateRequest
	if c.Request.ContentLength != 0 {
		var parsed sessmodel.SessionCreateRequest
		if err := c.ShouldBindJSON(&parsed); err != nil && err != io.EOF {
			web.WriteRequestInvalid(c)
			return
		}
		body = &parsed
	}
	created, err := ctl.service.Create(auth.User.ID, body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/sessions/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *SessionController) ListSessions(c *gin.Context) {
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
	unbound, _ := strconv.ParseBool(c.DefaultQuery("unbound", "false"))
	res, err := ctl.service.List(auth.User.ID, page, pageSize, c.Query("project_id"), unbound, c.Query("q"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SessionController) GetSession(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Get(auth.User.ID, c.Param("session_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SessionController) UpdateSession(c *gin.Context) {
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
	req, err := sessmodel.ParseSessionUpdateRequest(raw)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Update(auth.User.ID, c.Param("session_id"), req)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SessionController) DeleteSession(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.service.Delete(auth.User.ID, c.Param("session_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
