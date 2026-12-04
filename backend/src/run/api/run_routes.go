package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"strconv"
	"time"

	"github.com/gin-gonic/gin"

	"athena-golang/src/run/service"
)

type runSubmitRequest struct {
	RequestID        string   `json:"request_id" binding:"required"`
	Text             string   `json:"text" binding:"required"`
	SkillIDs         []string `json:"skill_ids"`
	InputFileIDs     []string `json:"input_file_ids"`
	KnowledgeBaseIDs []string `json:"knowledge_base_ids"`
	ModelProfileID   *string  `json:"model_profile_id"`
}

type runAnswerRequest struct {
	RequestID string `json:"request_id" binding:"required"`
	Text      string `json:"text" binding:"required"`
}

type runApprovalRequest struct {
	ExpectedScriptSHA256 string `json:"expected_script_sha256"`
	RequestID            string `json:"request_id" binding:"required"`
	Decision             string `json:"decision" binding:"required"`
}

// RegisterRunRoutes 注册 /api/v1/sessions/:session_id/runs 全部 REST 与 SSE 路由。
func RegisterRunRoutes(r gin.IRouter, svc *run.RunService, streamSvc *run.RunStreamService, cookieName string) {
	if cookieName == "" {
		cookieName = filter.DefaultCookieName
	}
	g := r.Group("/api/v1/sessions/:session_id/runs")

	g.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var raw map[string]any
		if err := c.ShouldBindJSON(&raw); err != nil {
			web.WriteSafeValidationError(c, "invalid_run_input")
			return
		}
		var req runSubmitRequest
		if v, ok := raw["request_id"].(string); ok {
			req.RequestID = v
		}
		if v, ok := raw["text"].(string); ok {
			req.Text = v
		}
		if v, ok := raw["model_profile_id"].(string); ok && v != "" {
			req.ModelProfileID = &v
		}
		_, hasKBOverride := raw["knowledge_base_ids"]
		if arr, ok := raw["knowledge_base_ids"].([]any); ok {
			for _, item := range arr {
				if s, ok := item.(string); ok {
					req.KnowledgeBaseIDs = append(req.KnowledgeBaseIDs, s)
				}
			}
		}
		if arr, ok := raw["skill_ids"].([]any); ok {
			for _, item := range arr {
				if s, ok := item.(string); ok {
					req.SkillIDs = append(req.SkillIDs, s)
				}
			}
		}
		if arr, ok := raw["input_file_ids"].([]any); ok {
			for _, item := range arr {
				if s, ok := item.(string); ok {
					req.InputFileIDs = append(req.InputFileIDs, s)
				}
			}
		}

		res, err := svc.Submit(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, run.SubmitInput{
			RequestID:        req.RequestID,
			Text:             req.Text,
			SkillIDs:         req.SkillIDs,
			InputFileIDs:     req.InputFileIDs,
			KnowledgeBaseIDs: req.KnowledgeBaseIDs,
			HasKBOverride:    hasKBOverride,
			ModelProfileID:   req.ModelProfileID,
			AuthSessionID:    authCtx.SessionID,
		})
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Location", "/api/v1/sessions/"+c.Param("session_id")+"/runs/"+res.ID)
		c.JSON(http.StatusCreated, res)
	})

	g.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		limit, _ := strconv.Atoi(c.DefaultQuery("limit", "20"))
		items, next, err := svc.List(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Query("cursor"), limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "next_cursor": next})
	})

	g.GET("/:run_id/reasoning", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		after, afterErr := strconv.Atoi(c.DefaultQuery("after_round", "0"))
		limit, limitErr := strconv.Atoi(c.DefaultQuery("limit", "8"))
		if afterErr != nil || limitErr != nil {
			web.WriteSafeValidationError(c, "run_reasoning_query_invalid")
			return
		}
		page, err := svc.ListReasoning(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), after, limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, page)
	})

	g.GET("/:run_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.Get(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.POST("/:run_id/cancel", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.Cancel(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.POST("/:run_id/retry", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req struct {
			RequestID      string `json:"request_id" binding:"required"`
			ConfirmUnknown bool   `json:"confirm_unknown"`
		}
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "run_input_invalid")
			return
		}
		res, err := svc.Retry(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"),
			authCtx.SessionID, req.RequestID, req.ConfirmUnknown)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Location", "/api/v1/sessions/"+c.Param("session_id")+"/runs/"+res.ID)
		c.JSON(http.StatusCreated, res)
	})

	g.POST("/:run_id/input-requests/:input_request_id/answer", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req runAnswerRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "invalid_run_input")
			return
		}
		res, err := svc.Answer(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), c.Param("input_request_id"), req.RequestID, req.Text)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.GET("/:run_id/events", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		afterSeq, cursorErr := strconv.ParseInt(c.DefaultQuery("after_sequence", "0"), 10, 64)
		limit, limitErr := strconv.Atoi(c.DefaultQuery("limit", "50"))
		if cursorErr != nil || limitErr != nil {
			web.WriteSafeValidationError(c, "run_events_query_invalid")
			return
		}
		items, next, err := svc.ListEvents(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), afterSeq, limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "next_after_sequence": next})
	})

	g.GET("/:run_id/tool-calls", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		afterOrd, cursorErr := strconv.ParseInt(c.DefaultQuery("after_ordinal", "0"), 10, 64)
		limit, limitErr := strconv.Atoi(c.DefaultQuery("limit", "50"))
		if cursorErr != nil || limitErr != nil {
			web.WriteSafeValidationError(c, "run_tool_calls_query_invalid")
			return
		}
		items, next, err := svc.ListToolCalls(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), afterOrd, limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "next_after_ordinal": next})
	})

	g.GET("/:run_id/tool-calls/:call_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		detail, err := svc.GetToolCall(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), c.Param("call_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, detail)
	})

	g.POST("/:run_id/tool-calls/:call_id/approval", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req runApprovalRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "invalid_approval_decision")
			return
		}
		res, err := svc.DecideToolApproval(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), c.Param("call_id"), req.RequestID, req.Decision, req.ExpectedScriptSHA256)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	if streamSvc != nil {
		g.GET("/:run_id/stream", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			if _, err := svc.Get(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id")); err != nil {
				web.WriteError(c, err)
				return
			}

			token, _ := c.Cookie(cookieName)
			c.Header("Content-Type", "text/event-stream")
			c.Header("Cache-Control", "no-cache, no-transform")
			c.Header("X-Accel-Buffering", "no")
			c.Status(http.StatusOK)

			flusher, _ := c.Writer.(http.Flusher)
			_ = streamSvc.Stream(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("run_id"), token, func(evt run.RunStreamEvent) error {
				wire, err := run.FormatSSEWire(evt)
				if err != nil {
					return err
				}
				_ = c.Writer.Flush
				_, wErr := c.Writer.Write(wire)
				if wErr != nil {
					return wErr
				}
				if flusher != nil {
					flusher.Flush()
				}
				return nil
			})
			_ = time.Millisecond // keep time imported if needed
		})
	}
}
