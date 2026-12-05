package controller

import (
	"net/http"
	"strconv"

	msgservice "athena-golang/src/message/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type MessageController struct {
	service *msgservice.MessageService
}

func NewMessageController(service *msgservice.MessageService) *MessageController {
	return &MessageController{service: service}
}

func (ctl *MessageController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/sessions/:session_id/messages", ctl.ListMessages)
}

func (ctl *MessageController) ListMessages(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var beforeSeq *int64
	if raw := c.Query("before_sequence"); raw != "" {
		v, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || v < 1 {
			web.WriteRequestInvalid(c)
			return
		}
		beforeSeq = &v
	}
	limit, err := strconv.Atoi(c.DefaultQuery("limit", "20"))
	if err != nil || limit < 1 || limit > 100 {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.ListConversation(c.Param("session_id"), auth.User.ID, beforeSeq, limit)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}
