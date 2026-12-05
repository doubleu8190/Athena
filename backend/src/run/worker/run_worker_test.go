package worker

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	filerepository "athena-golang/src/file/repository"
	fileservice "athena-golang/src/file/service"
	kbrepository "athena-golang/src/knowledge/repository"
	llmclient "athena-golang/src/llm/client"
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	mcprepository "athena-golang/src/mcp/repository"
	msgrepository "athena-golang/src/message/repository"
	msgservice "athena-golang/src/message/service"
	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	projrepository "athena-golang/src/project/repository"
	runentity "athena-golang/src/run/entity"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	"athena-golang/src/security/crypto"
	sessrepository "athena-golang/src/session/repository"
	skillrepository "athena-golang/src/skill/repository"
	skillservice "athena-golang/src/skill/service"
	"athena-golang/src/storage"
	subrepository "athena-golang/src/subagent/repository"
	subservice "athena-golang/src/subagent/service"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"
	toolrt "athena-golang/src/tool/runtime"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rwRes struct{ n int64 }

func (r rwRes) LastInsertId() (int64, error) { return 0, nil }
func (r rwRes) RowsAffected() (int64, error) { return r.n, nil }

type rwRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *rwRows) Columns() []string { return r.cols }
func (r *rwRows) Close() error      { return nil }
func (r *rwRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type rwH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	rwOnce sync.Once
	rwMu   sync.Mutex
	rwHs   = map[string]*rwH{}
)

type rwDrv struct{}

func (d *rwDrv) Open(dsn string) (driver.Conn, error) {
	rwMu.Lock()
	h := rwHs[dsn]
	rwMu.Unlock()
	return &rwConn{h: h}, nil
}

type rwConn struct{ h *rwH }

func (c *rwConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rwConn) Close() error                        { return nil }
func (c *rwConn) Begin() (driver.Tx, error)           { return &rwTx{}, nil }
func (c *rwConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rwTx{}, nil
}
func (c *rwConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return rwRes{n: 1}, nil
}
func (c *rwConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &rwRows{}, nil
}

type rwTx struct{}

func (t *rwTx) Commit() error   { return nil }
func (t *rwTx) Rollback() error { return nil }

type sseRT func(*http.Request) (*http.Response, error)

func (f sseRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func sseResponse(chunks ...string) *http.Response {
	var sb strings.Builder
	for _, c := range chunks {
		sb.WriteString("data: " + c + "\n\n")
	}
	sb.WriteString("data: [DONE]\n\n")
	return &http.Response{
		StatusCode: 200,
		Header:     http.Header{"Content-Type": []string{"text/event-stream"}},
		Body:       io.NopCloser(strings.NewReader(sb.String())),
	}
}

func TestRunWorkerContextAssemblerAndSubagentCoordinator(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cancelCount := int64(0)
	var existingToolCalls [][]driver.Value
	childStatus := "completed"
	var parentStatus = "waiting_for_subagents"
	triggerTokens := int64(100000)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	sealed, _ := cipher.Seal("mp1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-test"})

	rwOnce.Do(func() { sql.Register("run_worker_mock_pg", &rwDrv{}) })
	rwMu.Lock()
	rwHs[t.Name()] = &rwH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rwRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rwRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "count(*)"):
				if strings.Contains(ql, "cancel_requested_at") {
					return &rwRows{cols: []string{"count"}, data: [][]driver.Value{{cancelCount}}}, nil
				}
				return &rwRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &rwRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"mp1"}}}, nil
			case strings.Contains(ql, "llm_default_model_profile"):
				return &rwRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "mp1"}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rwRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "api_key_ciphertext", "api_key_nonce", "api_key_key_version", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", sealed.Ciphertext, sealed.Nonce, int64(1), true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, "llm_current_compression_policy"):
				return &rwRows{cols: []string{"singleton_id", "policy_version_id"}, data: [][]driver.Value{{int64(1), "cp1"}}}, nil
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &rwRows{cols: []string{"id", "compression_model_profile_id", "trigger_tokens", "recent_token_cap", "created_at"}, data: [][]driver.Value{{"cp1", "mp1", triggerTokens, int64(10), now}}}, nil
			case strings.Contains(ql, "system_prompt_settings"):
				return &rwRows{cols: []string{"prompt_type", "current_version_id"}, data: [][]driver.Value{{"main", "sp1"}}}, nil
			case strings.Contains(ql, "system_prompt_versions"):
				return &rwRows{cols: []string{"id", "prompt_type", "content", "created_at"}, data: [][]driver.Value{{"sp1", "main", "System prompt", now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &rwRows{cols: []string{"id", "email", "display_name", "employee_no", "job_title", "role", "status"}, data: [][]driver.Value{{"u1", "a@b.c", "Alice", "E1", "Eng", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "user_departments"`):
				return &rwRows{cols: []string{"user_id", "department_id", "is_primary"}, data: [][]driver.Value{{"u1", "d1", true}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &rwRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "R&D", "active"}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rwRows{cols: []string{"id", "owner_id", "project_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", "p1", int64(2), now, now}}}, nil
			case strings.Contains(ql, `from "projects"`):
				return &rwRows{cols: []string{"id", "owner_id", "name", "instructions", "created_at", "updated_at"}, data: [][]driver.Value{{"p1", "u1", "Proj", "Be concise", now, now}}}, nil
			case strings.Contains(ql, `from "conversation_messages"`):
				return &rwRows{
					cols: []string{"id", "session_id", "role", "status", "sequence", "parts", "created_at"},
					data: [][]driver.Value{
						{"m1", "s1", "user", "completed", int64(1), `[{"type":"text","text":"hello 1"}]`, now},
						{"m2", "s1", "assistant", "completed", int64(2), `[{"type":"text","text":"reply 1"}]`, now},
						{"m3", "s1", "user", "completed", int64(3), `[{"type":"text","text":"hello 2"},{"type":"file","file_id":"f1","filename":"a.txt","mime_type":"text/plain"}]`, now},
					},
				}, nil
			case strings.Contains(ql, `from "execution_messages"`):
				return &rwRows{
					cols: []string{"id", "session_id", "run_id", "role", "parts", "tool_call_id", "created_at"},
					data: [][]driver.Value{{"em1", "s1", "r1", "user", `[{"type":"text","text":"subtask"}]`, nil, now}},
				}, nil
			case strings.Contains(ql, `from "session_context_summaries"`):
				return &rwRows{cols: []string{"id"}}, nil
			case strings.Contains(ql, `from "knowledge_bases"`):
				return &rwRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB1", "personal", now, now}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				return &rwRows{
					cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "created_at", "updated_at"},
					data: [][]driver.Value{{"sub1", "researcher", "Researcher", "Desc", "Research prompt", true, "company", now, now}},
				}, nil
			case strings.Contains(ql, `from "run_tool_calls"`):
				if len(existingToolCalls) == 0 {
					return &rwRows{cols: []string{"id"}}, nil
				}
				return &rwRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "call_message_id", "round"},
					data: existingToolCalls,
				}, nil
			case strings.Contains(ql, `from "run_input_requests"`):
				return &rwRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "answer_text", "created_at"}, data: [][]driver.Value{{"ir1", "r1", "s1", "answered", "Q?", "Ans", now}}}, nil
			case strings.Contains(ql, `from "runs"`):
				if strings.Contains(ql, "parent_run_id") {
					return &rwRows{
						cols: []string{"id", "session_id", "owner_id", "status", "parent_run_id", "parent_tool_call_id", "subagent_slug", "created_at", "updated_at"},
						data: [][]driver.Value{{"sub_r1", "s1", "u1", childStatus, "r1", "rtc1", "researcher", now, now}},
					}, nil
				}
				return &rwRows{
					cols: []string{"id", "session_id", "owner_id", "status", "execution_epoch", "created_at", "updated_at"},
					data: [][]driver.Value{{"r1", "s1", "u1", parentStatus, int64(1), now, now}},
				}, nil
			default:
				return &rwRows{}, nil
			}
		},
	}
	rwMu.Unlock()
	t.Cleanup(func() { rwMu.Lock(); delete(rwHs, t.Name()); rwMu.Unlock() })

	sqlDB, _ := sql.Open("run_worker_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	props := &config.AthenaProperties{}
	props.Workers.Run.MaxToolRounds = 4
	props.Workers.Run.ToolConcurrency = 2
	props.Workers.Run.WorkerConcurrency = 1

	um := orgrepository.NewUserRepository(db)
	dm := orgrepository.NewDepartmentRepository(db)
	udm := orgrepository.NewUserDepartmentRepository(db)
	dsm := orgrepository.NewDeptAdminScopeRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	accSvc := accservice.NewAccessPolicyService(db, um, dm, udm, dsm, accrepository.NewResourceVisibilityGrantRepository(db))
	_ = cipher
	llmSvc := llmservice.NewModelProfileService(
		db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		asm, um, cipher,
	)
	spSvc := spservice.NewSystemPromptService(db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db), asm, um)
	prefSvc := prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), um)
	sm := sessrepository.NewSessionRepository(db)
	pm := projrepository.NewProjectRepository(db)
	cmm := msgrepository.NewConversationMessageRepository(db)
	emw := msgservice.NewExecutionMessageWriter(db, msgrepository.NewExecutionMessageRepository(db))
	rm := runrepository.NewRunRepository(db)
	tcm := runrepository.NewRunToolCallRepository(db)
	irm := runrepository.NewRunInputRequestRepository(db)
	sumM := runrepository.NewSessionContextSummaryRepository(db)
	pub := runservice.NewRunEventPublisher(db, rm, runrepository.NewRunEventRepository(db), nil)
	rs := runservice.NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db))
	fileSvc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sm, storage.NewObjectStorageService(config.StorageProperties{}))
	skillSvc := skillservice.NewSkillService(db, skillrepository.NewSkillRepository(db), skillrepository.NewSkillVersionRepository(db), skillrepository.NewSkillExecutionRepository(db), accSvc, storage.NewObjectStorageService(config.StorageProperties{}))
	subSvc := subservice.NewSubagentService(db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc)
	bridge := toolrt.NewAthenaToolExecutionBridge(props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, nil, nil, nil, fileSvc, prefSvc, skillSvc, nil, nil, nil)

	callNo := 0
	var httpResponder func(req *http.Request) (*http.Response, error)
	cli := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: sseRT(func(r *http.Request) (*http.Response, error) {
		return httpResponder(r)
	})})

	assembler := NewRunContextAssembler(sm, pm, cmm, emw, sumM, um, dm, udm, kbrepository.NewKnowledgeBaseRepository(db), skillSvc, fileSvc, llmSvc, spSvc, prefSvc, cli, pub)
	coord := NewSubagentRunCoordinator(db, rm, tcm, emw, subSvc, llmSvc, pub)
	sched := NewRunWorkerScheduler(props, rm, tcm, irm, sm, cmm, emw, llmSvc, cli, bridge, pub, rs, nil, assembler, coord)

	// 1. Normal completion with reasoning + text_delta
	httpResponder = func(*http.Request) (*http.Response, error) {
		return sseResponse(
			`{"choices":[{"delta":{"reasoning_content":"step 1"}}]}`,
			`{"choices":[{"delta":{"content":"Hello final!"}}],"usage":{"prompt_tokens":10,"completion_tokens":5}}`,
		), nil
	}
	mpID, trigID := "mp1", "m1"
	run1 := &runentity.RunEntity{
		ID: "r1", SessionID: "s1", OwnerID: "u1", Status: "running",
		ModelConfigVersionID: &mpID, TriggerMessageID: &trigID, ExecutionEpoch: 1,
		KnowledgeBaseIDs: typehandler.StringList{"kb1"},
	}
	sched.executeRun(context.Background(), run1)
	if run1.Status != "completed" {
		ec := ""
		if run1.SafeErrorCode != nil {
			ec = *run1.SafeErrorCode
		}
		t.Fatalf("expected completed, got %s (err=%s)", run1.Status, ec)
	}

	// 2. Context compression trigger path
	triggerTokens = 1
	httpResponder = func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Accept") == "text/event-stream" {
			return sseResponse(`{"choices":[{"delta":{"content":"After compress"}}]}`), nil
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"Compact summary"}}]}`)),
		}, nil
	}
	runComp := &runentity.RunEntity{ID: "r_comp", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runComp)
	if runComp.Status != "completed" {
		t.Fatalf("expected completed after compression, got %s", runComp.Status)
	}
	triggerTokens = 100000

	// 3. Tool call round (list_session_files) -> then final answer
	callNo = 0
	httpResponder = func(*http.Request) (*http.Response, error) {
		callNo++
		if callNo == 1 {
			return sseResponse(`{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_1","type":"function","function":{"name":"list_session_files","arguments":"{}"}}]}}]}`), nil
		}
		return sseResponse(`{"choices":[{"delta":{"content":"Done with tools"}}]}`), nil
	}
	run2 := &runentity.RunEntity{ID: "r2", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), run2)
	if run2.Status != "completed" {
		t.Fatalf("expected completed after tool call, got %s", run2.Status)
	}

	// 4. Request user input pause
	httpResponder = func(*http.Request) (*http.Response, error) {
		return sseResponse(`{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_in","type":"function","function":{"name":"request_user_input","arguments":"{\"question\":\"Which env?\"}"}}]}}]}`), nil
	}
	run3 := &runentity.RunEntity{ID: "r3", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), run3)
	if run3.Status != "waiting_for_input" {
		t.Fatalf("expected waiting_for_input, got %s", run3.Status)
	}

	// 5. Subagent dispatch & terminal wake-up
	parentRun := &runentity.RunEntity{ID: "r1", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID}
	tcRec := &runentity.RunToolCallEntity{ID: "rtc1", ToolCallID: "call_sub"}
	if ok, _ := coord.DispatchAndSuspendParent(context.Background(), parentRun, tcRec, map[string]any{
		"tasks": []any{map[string]any{"subagent_slug": "researcher", "task": "Investigate"}},
	}); !ok || parentRun.Status != "waiting_for_subagents" {
		t.Fatalf("DispatchAndSuspendParent failed: ok=%v status=%s", ok, parentRun.Status)
	}
	// Invalid dispatch cases
	if ok, _ := coord.DispatchAndSuspendParent(context.Background(), parentRun, tcRec, map[string]any{}); ok {
		t.Fatal("empty tasks should fail")
	}
	if ok, _ := coord.DispatchAndSuspendParent(context.Background(), parentRun, tcRec, map[string]any{
		"tasks": []any{map[string]any{"subagent_slug": "missing", "task": "x"}},
	}); ok {
		t.Fatal("missing slug should fail")
	}

	// Sub-run execution & OnSubRunTerminal
	parentID, ptcID, subPrompt := "r1", "rtc1", "Sub prompt"
	subRun := &runentity.RunEntity{
		ID: "sub_r1", SessionID: "s1", OwnerID: "u1", Status: "running",
		ModelConfigVersionID: &mpID, ParentRunID: &parentID, ParentToolCallID: &ptcID,
		SubagentSystemPrompt: &subPrompt, ExecutionEpoch: 1,
	}
	httpResponder = func(*http.Request) (*http.Response, error) {
		return sseResponse(`{"choices":[{"delta":{"content":"Subagent answer"}}]}`), nil
	}
	sched.executeRun(context.Background(), subRun)
	if subRun.Status != "completed" {
		t.Fatalf("expected subRun completed, got %s", subRun.Status)
	}

	// 6. Cancelled run path
	cancelCount = 1
	runCancel := &runentity.RunEntity{ID: "r_cancel", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runCancel)
	if runCancel.Status != "cancelled" {
		t.Fatalf("expected cancelled, got %s", runCancel.Status)
	}
	cancelCount = 0

	// 7. Run() with immediately canceled context
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	sched.Run(ctx)
}
