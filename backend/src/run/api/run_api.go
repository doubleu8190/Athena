package api

import (
	"fmt"
	"net/http"
	"strconv"

	runmodel "athena-golang/src/run/model"
	runservice "athena-golang/src/run/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type RunAPI struct {
	runService       *runservice.RunService
	runStreamService *runservice.RunStreamService
	reasoningService *runservice.RunReasoningService
}

func NewRunAPI(
	runService *runservice.RunService,
	runStreamService *runservice.RunStreamService,
	reasoningService *runservice.RunReasoningService,
) *RunAPI {
	return &RunAPI{
		runService:       runService,
		runStreamService: runStreamService,
		reasoningService: reasoningService,
	}
}

func (ctl *RunAPI) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/sessions/:session_id/runs", ctl.CreateRun)
	r.GET("/api/v1/sessions/:session_id/runs", ctl.ListRuns)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id", ctl.GetRun)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/reasoning", ctl.ListReasoning)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/events", ctl.ListEvents)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/events/stream", ctl.StreamEvents)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/stream", ctl.StreamEvents)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/tool-calls", ctl.ListToolCalls)
	r.GET("/api/v1/sessions/:session_id/runs/:run_id/tool-calls/:call_id", ctl.GetToolCall)
	r.POST("/api/v1/sessions/:session_id/runs/:run_id/cancel", ctl.CancelRun)
	r.POST("/api/v1/sessions/:session_id/runs/:run_id/retry", ctl.RetryRun)
	r.POST("/api/v1/sessions/:session_id/runs/:run_id/tool-calls/:call_id/approval", ctl.ApproveToolCall)
	r.POST("/api/v1/sessions/:session_id/runs/:run_id/answer", ctl.AnswerInput)
	r.POST("/api/v1/sessions/:session_id/runs/:run_id/input-requests/:input_request_id/answer", ctl.AnswerInput)
}

func (ctl *RunAPI) CreateRun(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body runmodel.RunSubmitRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	created, err := ctl.runService.CreateRun(c.Param("session_id"), auth.User.ID, auth.SessionID, c.GetHeader("Idempotency-Key"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Location", "/api/v1/sessions/"+c.Param("session_id")+"/runs/"+created.ID)
	c.JSON(http.StatusCreated, created)
}

func (ctl *RunAPI) ListRuns(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	limit, _ := strconv.Atoi(c.DefaultQuery("limit", "20"))
	res, err := ctl.runService.ListRuns(c.Param("session_id"), auth.User.ID, limit)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) GetRun(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.runService.GetRun(c.Param("session_id"), auth.User.ID, c.Param("run_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) ListReasoning(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	afterRound, _ := strconv.ParseInt(c.DefaultQuery("after_round", "0"), 10, 64)
	res, err := ctl.reasoningService.ListReasoning(c.Param("session_id"), auth.User.ID, c.Param("run_id"), afterRound)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) ListEvents(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	afterSeq, _ := strconv.ParseInt(c.DefaultQuery("after_sequence", "0"), 10, 64)
	limit, _ := strconv.Atoi(c.DefaultQuery("limit", "100"))
	res, err := ctl.runService.ListEvents(c.Param("session_id"), auth.User.ID, c.Param("run_id"), afterSeq, limit)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) StreamEvents(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	afterSeq, _ := strconv.ParseInt(c.DefaultQuery("after_sequence", "0"), 10, 64)
	if rawLastID := c.GetHeader("Last-Event-ID"); rawLastID != "" {
		if parsed, err := strconv.ParseInt(rawLastID, 10, 64); err == nil && parsed > afterSeq {
			afterSeq = parsed
		}
	}
	// 设置 SSE 必需的响应头
	c.Header("Content-Type", "text/event-stream")
	c.Header("Cache-Control", "no-cache")
	c.Header("Connection", "keep-alive")
	// 如果经过 Nginx 代理，禁用缓冲防止流式数据被攒在一起返回
	c.Header("X-Accel-Buffering", "no")
	c.Status(http.StatusOK)
	flusher, _ := c.Writer.(http.Flusher)

	_ = ctl.runStreamService.StreamEvents(
		c.Request.Context(),
		c.Param("session_id"),
		auth.User.ID,
		c.Param("run_id"),
		afterSeq,
		func(eventID, eventType string, data []byte) error {
			if _, err := fmt.Fprintf(c.Writer, "id: %s\nevent: %s\ndata: %s\n\n", eventID, eventType, data); err != nil {
				return err
			}
			if flusher != nil {
				flusher.Flush()
			}
			return nil
		},
	)
}

func (ctl *RunAPI) ListToolCalls(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.runService.ListToolCalls(c.Param("session_id"), auth.User.ID, c.Param("run_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) GetToolCall(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.runService.GetToolCall(c.Param("session_id"), auth.User.ID, c.Param("run_id"), c.Param("call_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) CancelRun(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.runService.CancelRun(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("run_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) RetryRun(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body runmodel.RunRetryRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.runService.RetryRun(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("run_id"), auth.SessionID, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) ApproveToolCall(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body runmodel.RunToolApprovalRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.runService.DecideToolApproval(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("run_id"), c.Param("call_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *RunAPI) AnswerInput(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body runmodel.RunAnswerRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.runService.AnswerInputRequest(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("run_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}
