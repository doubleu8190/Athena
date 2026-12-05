package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	msgrepository "athena-golang/src/message/repository"
	orgrepository "athena-golang/src/org/repository"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rcRes struct{ n int64 }

func (r rcRes) LastInsertId() (int64, error) { return 0, nil }
func (r rcRes) RowsAffected() (int64, error) { return r.n, nil }

type rcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *rcRows) Columns() []string { return r.cols }
func (r *rcRows) Close() error      { return nil }
func (r *rcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type rcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	rcOnce sync.Once
	rcMu   sync.Mutex
	rcHs   = map[string]*rcH{}
)

type rcDrv struct{}

func (d *rcDrv) Open(dsn string) (driver.Conn, error) {
	rcMu.Lock()
	h := rcHs[dsn]
	rcMu.Unlock()
	return &rcConn{h: h}, nil
}

type rcConn struct{ h *rcH }

func (c *rcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rcConn) Close() error                        { return nil }
func (c *rcConn) Begin() (driver.Tx, error)           { return &rcTx{}, nil }
func (c *rcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rcTx{}, nil
}
func (c *rcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return rcRes{n: 1}, nil
}
func (c *rcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &rcRows{}, nil
}

type rcTx struct{}

func (t *rcTx) Commit() error   { return nil }
func (t *rcTx) Rollback() error { return nil }

func TestRunController(t *testing.T) {
	gin.SetMode(gin.TestMode)
	now := time.Now().UTC().Truncate(time.Second)
	runStatus := "failed"

	rcOnce.Do(func() { sql.Register("run_ctl_mock_pg", &rcDrv{}) })
	rcMu.Lock()
	rcHs[t.Name()] = &rcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rcRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rcRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &rcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &rcRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"mp1"}}}, nil
			case strings.Contains(ql, "llm_default_model_profile"):
				return &rcRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "mp1"}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rcRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rcRows{cols: []string{"id", "owner_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", int64(1), now, now}}}, nil
			case strings.Contains(ql, "run_requests"):
				return &rcRows{cols: []string{"id"}}, nil
			case strings.Contains(ql, "run_events"):
				return &rcRows{cols: []string{"id", "run_id", "session_id", "sequence", "type", "payload", "created_at"}, data: [][]driver.Value{{"e1", "r1", "s1", int64(1), "completed", `{}`, now}}}, nil
			case strings.Contains(ql, "run_tool_calls"):
				return &rcRows{cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "round"}, data: [][]driver.Value{{"tc1", "r1", "s1", "call1", int64(1), "t1", "builtin", "echo", "pending_approval", int64(1)}}}, nil
			case strings.Contains(ql, "run_input_requests"):
				return &rcRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "created_at"}, data: [][]driver.Value{{"ir1", "r1", "s1", "pending", "Q?", now}}}, nil
			case strings.Contains(ql, "run_reasoning_rounds") && !strings.Contains(ql, "from runs"):
				return &rcRows{cols: []string{"run_id", "round_no", "text", "created_at"}, data: [][]driver.Value{{"r1", int64(1), "think", now}}}, nil
			case strings.Contains(ql, "from runs") || strings.Contains(ql, `from "runs"`):
				if strings.Contains(ql, "parent_run_id") {
					return &rcRows{cols: []string{"id"}}, nil
				}
				return &rcRows{cols: []string{"id", "session_id", "owner_id", "status", "model_config_version_id", "execution_epoch", "created_at", "updated_at", "has_reasoning"}, data: [][]driver.Value{{"r1", "s1", "u1", runStatus, "mp1", int64(1), now, now, true}}}, nil
			default:
				return &rcRows{}, nil
			}
		},
	}
	rcMu.Unlock()
	t.Cleanup(func() { rcMu.Lock(); delete(rcHs, t.Name()); rcMu.Unlock() })

	sqlDB, _ := sql.Open("run_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	llmSvc := llmservice.NewModelProfileService(
		db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), cipher,
	)
	spSvc := spservice.NewSystemPromptService(
		db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db),
		authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db),
	)
	rm := runrepository.NewRunRepository(db)
	em := runrepository.NewRunEventRepository(db)
	pub := runservice.NewRunEventPublisher(db, rm, em, nil)
	runSvc := runservice.NewRunService(
		db, rm, em, runrepository.NewRunToolCallRepository(db), runrepository.NewRunInputRequestRepository(db),
		runrepository.NewRunRequestRepository(db), sessrepository.NewSessionRepository(db),
		msgrepository.NewConversationMessageRepository(db), llmSvc, spSvc, pub,
	)
	ctl := NewRunController(runSvc, runservice.NewRunStreamService(runSvc, nil), runservice.NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db)))

	withAuth := true
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}, SessionID: "as1"})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	do := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		return w
	}

	withAuth = false
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401")
	}
	withAuth = true

	if w := do(http.MethodPost, "/api/v1/sessions/s1/runs", `{"content":"Hello"}`); w.Code != http.StatusCreated {
		t.Fatalf("CreateRun: %d %s", w.Code, w.Body.String())
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs", ""); w.Code != http.StatusOK {
		t.Fatalf("ListRuns: %d", w.Code)
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1", ""); w.Code != http.StatusOK {
		t.Fatalf("GetRun: %d", w.Code)
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1/reasoning", ""); w.Code != http.StatusOK {
		t.Fatalf("ListReasoning: %d", w.Code)
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1/events", ""); w.Code != http.StatusOK {
		t.Fatalf("ListEvents: %d", w.Code)
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1/stream", ""); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "event: snapshot") {
		t.Fatalf("StreamEvents: %d %s", w.Code, w.Body.String())
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1/tool-calls", ""); w.Code != http.StatusOK {
		t.Fatalf("ListToolCalls: %d", w.Code)
	}
	if w := do(http.MethodGet, "/api/v1/sessions/s1/runs/r1/tool-calls/tc1", ""); w.Code != http.StatusOK {
		t.Fatalf("GetToolCall: %d", w.Code)
	}
	if w := do(http.MethodPost, "/api/v1/sessions/s1/runs/r1/cancel", ""); w.Code != http.StatusOK {
		t.Fatalf("CancelRun: %d", w.Code)
	}
	if w := do(http.MethodPost, "/api/v1/sessions/s1/runs/r1/retry", `{"request_id":"req-1","confirm_unknown":true}`); w.Code != http.StatusOK {
		t.Fatalf("RetryRun: %d %s", w.Code, w.Body.String())
	}
	if w := do(http.MethodPost, "/api/v1/sessions/s1/runs/r1/tool-calls/tc1/approval", `{"decision":"approve"}`); w.Code != http.StatusOK {
		t.Fatalf("ApproveToolCall: %d %s", w.Code, w.Body.String())
	}
	if w := do(http.MethodPost, "/api/v1/sessions/s1/runs/r1/answer", `{"answer":"Yes"}`); w.Code != http.StatusOK {
		t.Fatalf("AnswerInput: %d %s", w.Code, w.Body.String())
	}
}
