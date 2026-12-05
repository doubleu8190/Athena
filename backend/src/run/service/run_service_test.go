package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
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
	runmodel "athena-golang/src/run/model"
	"athena-golang/src/security/crypto"
	sessrepository "athena-golang/src/session/repository"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rsRes struct{ n int64 }

func (r rsRes) LastInsertId() (int64, error) { return 0, nil }
func (r rsRes) RowsAffected() (int64, error) { return r.n, nil }

type rsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *rsRows) Columns() []string { return r.cols }
func (r *rsRows) Close() error      { return nil }
func (r *rsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type rsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	rsOnce sync.Once
	rsMu   sync.Mutex
	rsHs   = map[string]*rsH{}
)

type rsDrv struct{}

func (d *rsDrv) Open(dsn string) (driver.Conn, error) {
	rsMu.Lock()
	h := rsHs[dsn]
	rsMu.Unlock()
	return &rsConn{h: h}, nil
}

type rsConn struct{ h *rsH }

func (c *rsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rsConn) Close() error                        { return nil }
func (c *rsConn) Begin() (driver.Tx, error)           { return &rsTx{}, nil }
func (c *rsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rsTx{}, nil
}
func (c *rsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return rsRes{n: 1}, nil
}
func (c *rsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &rsRows{}, nil
}

type rsTx struct{}

func (t *rsTx) Commit() error   { return nil }
func (t *rsTx) Rollback() error { return nil }

func TestRunServiceStreamReasoningAndAutoTitle(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	runStatus := "waiting_for_approval"
	activeRunCount := int64(0)
	unknownCallCount := int64(0)
	var sessTitle any = nil

	rsOnce.Do(func() { sql.Register("run_svc_mock_pg", &rsDrv{}) })
	rsMu.Lock()
	rsHs[t.Name()] = &rsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rsRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rsRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "count(*)"):
				if strings.Contains(ql, "run_tool_calls") {
					return &rsRows{cols: []string{"count"}, data: [][]driver.Value{{unknownCallCount}}}, nil
				}
				return &rsRows{cols: []string{"count"}, data: [][]driver.Value{{activeRunCount}}}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &rsRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"mp1"}}}, nil
			case strings.Contains(ql, "llm_default_model_profile"):
				return &rsRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "mp1"}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rsRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, "system_prompt_settings"):
				return &rsRows{cols: []string{"prompt_type", "current_version_id"}, data: [][]driver.Value{{"main", "sp1"}}}, nil
			case strings.Contains(ql, "system_prompt_versions"):
				return &rsRows{cols: []string{"id", "prompt_type", "content", "created_at"}, data: [][]driver.Value{{"sp1", "main", "You are Athena", now}}}, nil
			case strings.Contains(ql, "llm_current_compression_policy"):
				return &rsRows{cols: []string{"singleton_id", "policy_version_id"}, data: [][]driver.Value{{int64(1), "cp1"}}}, nil
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &rsRows{cols: []string{"id", "compression_model_profile_id", "trigger_tokens", "recent_token_cap", "created_at"}, data: [][]driver.Value{{"cp1", "mp1", int64(80000), int64(8000), now}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rsRows{cols: []string{"id", "owner_id", "title", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", sessTitle, int64(1), now, now}}}, nil
			case strings.Contains(ql, "run_requests"):
				return &rsRows{cols: []string{"id"}}, nil
			case strings.Contains(ql, "run_events"):
				return &rsRows{cols: []string{"id", "run_id", "session_id", "sequence", "type", "payload", "created_at"}, data: [][]driver.Value{
					{"e1", "r1", "s1", int64(1), "text_delta", `{"text":"hi"}`, now},
					{"e2", "r1", "s1", int64(2), "reasoning_delta", `{"text":"think"}`, now},
					{"e3", "r1", "s1", int64(3), "completed", `{}`, now},
				}}, nil
			case strings.Contains(ql, "run_tool_calls"):
				return &rsRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "call_message_id", "requires_approval", "round"},
					data: [][]driver.Value{{"tc1", "r1", "s1", "call1", int64(1), "builtin_sandbox_execute", "builtin", "sandbox_execute", "pending_approval", "em1", true, int64(1)}},
				}, nil
			case strings.Contains(ql, "execution_messages"):
				return &rsRows{
					cols: []string{"id", "session_id", "run_id", "role", "parts", "created_at"},
					data: [][]driver.Value{{"em1", "s1", "r1", "assistant", `[{"type":"tool_call","tool_call_id":"call1","arguments":{"runtime":"python","script":"print(1)"}}]`, now}},
				}, nil
			case strings.Contains(ql, "run_input_requests"):
				return &rsRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "created_at"}, data: [][]driver.Value{{"ir1", "r1", "s1", "pending", "Need info?", now}}}, nil
			case strings.Contains(ql, "run_reasoning_rounds") && !strings.Contains(ql, "from runs"):
				return &rsRows{cols: []string{"run_id", "round_no", "text", "created_at"}, data: [][]driver.Value{{"r1", int64(1), "thought", now}}}, nil
			case strings.Contains(ql, "from runs") || strings.Contains(ql, `from "runs"`):
				if strings.Contains(ql, "parent_run_id") {
					return &rsRows{cols: []string{"id"}}, nil
				}
				return &rsRows{
					cols: []string{"id", "session_id", "owner_id", "status", "model_config_version_id", "execution_epoch", "created_at", "updated_at", "has_reasoning"},
					data: [][]driver.Value{{"r1", "s1", "u1", runStatus, "mp1", int64(1), now, now, true}},
				}, nil
			default:
				return &rsRows{}, nil
			}
		},
	}
	rsMu.Unlock()
	t.Cleanup(func() { rsMu.Lock(); delete(rsHs, t.Name()); rsMu.Unlock() })

	sqlDB, _ := sql.Open("run_svc_mock_pg", t.Name())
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
	tcm := runrepository.NewRunToolCallRepository(db)
	irm := runrepository.NewRunInputRequestRepository(db)
	rqm := runrepository.NewRunRequestRepository(db)
	sm := sessrepository.NewSessionRepository(db)
	cmm := msgrepository.NewConversationMessageRepository(db)
	pub := NewRunEventPublisher(db, rm, em, nil)
	rs := NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db))
	svc := NewRunService(db, rm, em, tcm, irm, rqm, sm, cmm, llmSvc, spSvc, pub)
	streamSvc := NewRunStreamService(svc, nil)

	// Event publisher & reasoning
	if ev, err := pub.Publish(context.Background(), "r1", "s1", "started", nil); err != nil || ev.Sequence != 2 {
		t.Fatalf("Publish failed: %+v %v", ev, err)
	}
	if err := rs.SaveRound("r1", 1, "  "); err != nil {
		t.Fatal(err)
	}
	if err := rs.SaveRound("r1", 1, "thought"); err != nil {
		t.Fatal(err)
	}
	if page, err := rs.ListReasoning("s1", "u1", "r1", 0); err != nil || len(page.Items) != 1 {
		t.Fatalf("ListReasoning failed: %+v %v", page, err)
	}

	// CreateRun (empty + valid + conflict)
	if _, err := svc.CreateRun("s1", "u1", "as1", "", nil); err == nil {
		t.Fatal("expected run_input_empty")
	}
	if res, err := svc.CreateRun("s1", "u1", "as1", "idem-1", &runmodel.RunSubmitRequest{Content: "Hello"}); err != nil || res.Status != "queued" {
		t.Fatalf("CreateRun failed: %+v %v", res, err)
	}
	activeRunCount = 1
	if _, err := svc.CreateRun("s1", "u1", "as1", "", &runmodel.RunSubmitRequest{Content: "Hello"}); err == nil {
		t.Fatal("expected session_has_active_run")
	}
	activeRunCount = 0

	// ListRuns, GetRun (with pending_approval sandbox projection), ListEvents, ListToolCalls, GetToolCall
	if res, err := svc.ListRuns("s1", "u1", 0); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListRuns failed: %v", err)
	}
	if res, err := svc.GetRun("s1", "u1", "r1"); err != nil || len(res.PendingApprovals) != 1 || res.PendingApprovals[0].SafeSandboxProjection == nil {
		t.Fatalf("GetRun pending approvals failed: %+v %v", res, err)
	}
	if res, err := svc.ListEvents("s1", "u1", "r1", 0, 0); err != nil || len(res.Items) != 3 {
		t.Fatalf("ListEvents failed: %v", err)
	}
	if res, err := svc.ListToolCalls("s1", "u1", "r1"); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListToolCalls failed: %v", err)
	}
	if res, err := svc.GetToolCall("s1", "u1", "r1", "tc1"); err != nil || res.ID != "tc1" {
		t.Fatalf("GetToolCall failed: %v", err)
	}

	// DecideToolApproval (invalid, approve, reject)
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "bad"}); err == nil {
		t.Fatal("expected approval_decision_invalid")
	}
	if res, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "approve"}); err != nil || res.Status != "queued" {
		t.Fatalf("DecideToolApproval approve failed: %+v %v", res, err)
	}
	if res, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "rejected"}); err != nil || res.Status != "queued" {
		t.Fatalf("DecideToolApproval reject failed: %+v %v", res, err)
	}

	// AnswerInputRequest
	runStatus = "waiting_for_input"
	if res, err := svc.GetRun("s1", "u1", "r1"); err != nil || res.PendingInput == nil {
		t.Fatalf("GetRun waiting_for_input failed: %+v %v", res, err)
	}
	if _, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "   "}); err == nil {
		t.Fatal("expected run_answer_empty")
	}
	if res, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "Yes"}); err != nil || res.Status != "queued" {
		t.Fatalf("AnswerInputRequest failed: %+v %v", res, err)
	}

	// CancelRun
	if res, err := svc.CancelRun(context.Background(), "s1", "u1", "r1"); err != nil || res.Status != "cancelled" {
		t.Fatalf("CancelRun failed: %+v %v", res, err)
	}

	// RetryRun
	runStatus = "failed"
	reqID := "retry-req-1"
	unknownCallCount = 1
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &reqID}); err == nil {
		t.Fatal("expected tool_retry_confirmation_required")
	}
	unknownCallCount = 0
	if res, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &reqID, ConfirmUnknown: true}); err != nil || res.ID == "" {
		t.Fatalf("RetryRun failed: %+v %v", res, err)
	}

	// StreamEvents (terminal run emits snapshot + historical events and returns)
	runStatus = "completed"
	var emitted []string
	if err := streamSvc.StreamEvents(context.Background(), "s1", "u1", "r1", 0, func(_, evType string, _ []byte) error {
		emitted = append(emitted, evType)
		return nil
	}); err != nil || len(emitted) != 4 {
		t.Fatalf("StreamEvents failed: emitted=%v err=%v", emitted, err)
	}

	// AutoTitleService fallback path
	at := NewAutoTitleService(sm, nil, nil)
	at.GenerateAndApplyTitle(context.Background(), "u1", "s1", "mp1", "请问 Go 单元测试怎么写？")
}
