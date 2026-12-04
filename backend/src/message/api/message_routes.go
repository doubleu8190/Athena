package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"

	"github.com/gin-gonic/gin"

	"athena-golang/src/message/service"
)

func RegisterMessageRoutes(r gin.IRouter, msgSvc *message.MessageService) {
	if msgSvc != nil {
		r.GET("/api/v1/sessions/:session_id/messages", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			var beforeSeq *int64
			if raw := c.Query("before_sequence"); raw != "" {
				v, err := strconv.ParseInt(raw, 10, 64)
				if err != nil || v < 1 {
					web.WriteSafeValidationError(c, "request_invalid")
					return
				}
				beforeSeq = &v
			}
			limit, _ := strconv.Atoi(c.DefaultQuery("limit", "20"))
			res, err := msgSvc.ListConversation(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, beforeSeq, limit)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, res)
		})
	}
}
