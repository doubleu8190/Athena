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
	"athena-golang/src/sandbox"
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

type rwFakeSandbox struct{}

func (rwFakeSandbox) IsIsolatedRuntimeAvailable() bool { return true }
func (rwFakeSandbox) IsRemote() bool                   { return false }
func (rwFakeSandbox) Execute(*sandbox.SandboxExecutionRequest) (*sandbox.SandboxExecutionResult, error) {
	return &sandbox.SandboxExecutionResult{ExitCode: 0, Stdout: "ok"}, nil
}

type rwxH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	rwxOnce sync.Once
	rwxMu   sync.Mutex
	rwxHs   = map[string]*rwxH{}
)

type rwxDrv struct{}

func (d *rwxDrv) Open(dsn string) (driver.Conn, error) {
	rwxMu.Lock()
	h := rwxHs[dsn]
	rwxMu.Unlock()
	return &rwxConn{h: h}, nil
}

type rwxConn struct{ h *rwxH }

func (c *rwxConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rwxConn) Close() error                        { return nil }
func (c *rwxConn) Begin() (driver.Tx, error)           { return &rwTx{}, nil }
func (c *rwxConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rwTx{}, nil
}
func (c *rwxConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return rwRes{n: 1}, nil
}
func (c *rwxConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &rwRows{}, nil
}

func TestRunWorkerApprovalResumeCompressionAndErrors(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	sealed, _ := cipher.Seal("mp1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-test"})

	var existingCalls [][]driver.Value
	var execMsgs [][]driver.Value
	triggerTokens := int64(1)
	llmErr := false

	rwxOnce.Do(func() { sql.Register("run_worker_extra_mock_pg", &rwxDrv{}) })
	rwxMu.Lock()
	rwxHs[t.Name()] = &rwxH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rwRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rwRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(5)}}}, nil
			case strings.Contains(ql, "count(*)"):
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
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &rwRows{
					cols: []string{"id", "compression_model_profile_id", "trigger_tokens", "recent_ratio", "recent_token_cap", "summary_ratio", "summary_token_cap", "created_at"},
					data: [][]driver.Value{{"cp1", "mp1", triggerTokens, 0.25, int64(5), 0.1, int64(500), now}},
				}, nil
			case strings.Contains(ql, "system_prompt_settings") || strings.Contains(ql, "system_prompt_versions"):
				return &rwRows{cols: []string{"id", "prompt_type", "content", "created_at"}, data: [][]driver.Value{{"sp1", "compression", "Summarize.", now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &rwRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"u1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &rwRows{cols: []string{"id", "slug", "scope", "current_version_id", "enabled", "script_requires_approval", "format", "created_at", "updated_at"}, data: [][]driver.Value{{"sk1", "demo", "company", "v1", true, true, "package", now, now}}}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				return &rwRows{cols: []string{"id", "skill_id", "ordinal", "guide", "manifest", "created_at"}, data: [][]driver.Value{{"v1", "sk1", int64(1), "Guide", `{"name":"Demo","description":"Desc"}`, now}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rwRows{cols: []string{"id", "owner_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", int64(4), now, now}}}, nil
			case strings.Contains(ql, `from "conversation_messages"`):
				return &rwRows{
					cols: []string{"id", "session_id", "role", "status", "sequence", "parts", "created_at"},
					data: [][]driver.Value{
						{"m1", "s1", "user", "completed", int64(1), `[{"type":"text","text":"First long message for compression testing"}]`, now},
						{"m2", "s1", "assistant", "completed", int64(2), `[{"type":"text","text":"First long reply for compression testing"}]`, now},
						{"m3", "s1", "user", "completed", int64(3), `[{"type":"text","text":"Second long message"}]`, now},
						{"m4", "s1", "assistant", "completed", int64(4), `[{"type":"text","text":"Second reply"}]`, now},
					},
				}, nil
			case strings.Contains(ql, `from "session_context_summaries"`):
				return &rwRows{cols: []string{"id"}}, nil
			case strings.Contains(ql, `from "run_tool_calls"`):
				if len(existingCalls) == 0 {
					return &rwRows{cols: []string{"id"}}, nil
				}
				return &rwRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "call_message_id", "approved_payload_sha256", "round"},
					data: existingCalls,
				}, nil
			case strings.Contains(ql, `from "execution_messages"`):
				if len(execMsgs) == 0 {
					return &rwRows{cols: []string{"id"}}, nil
				}
				return &rwRows{
					cols: []string{"id", "session_id", "run_id", "role", "parts", "tool_call_id", "created_at"},
					data: execMsgs,
				}, nil
			case strings.Contains(ql, `from "run_input_requests"`):
				return &rwRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "answer_text", "created_at"}, data: [][]driver.Value{{"ir1", "r1", "s1", "answered", "Q?", "Yes!", now}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				return &rwRows{cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"sub1", "helper", "Helper", "D", "P", true, "company", now, now}}}, nil
			default:
				return &rwRows{}, nil
			}
		},
	}
	rwxMu.Unlock()
	t.Cleanup(func() { rwxMu.Lock(); delete(rwxHs, t.Name()); rwxMu.Unlock() })

	sqlDB, _ := sql.Open("run_worker_extra_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	props := &config.AthenaProperties{
		Sandbox: config.SandboxProperties{Mode: "local", ToolEnabled: true, ToolRequiresApproval: true, TimeoutSeconds: 5, MaxTimeoutSeconds: 10},
	}
	props.Workers.Run.MaxToolRounds = 4
	props.Workers.Run.ToolConcurrency = 2

	um := orgrepository.NewUserRepository(db)
	accSvc := accservice.NewAccessPolicyService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	llmSvc := llmservice.NewModelProfileService(
		db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db), um, cipher,
	)
	spSvc := spservice.NewSystemPromptService(db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db), authrepository.NewAuthSessionRepository(db), um)
	prefSvc := prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), um)
	sm := sessrepository.NewSessionRepository(db)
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
	sbExec := sandbox.NewSandboxToolExecutor(rwFakeSandbox{}, sandbox.NewSandboxWorkspaceService(fileSvc, props), props)
	subSvc := subservice.NewSubagentService(db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc)
	bridge := toolrt.NewAthenaToolExecutionBridge(props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, nil, nil, nil, fileSvc, prefSvc, skillSvc, nil, sbExec, nil)

	var respFn func(*http.Request) (*http.Response, error)
	cli := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: sseRT(func(r *http.Request) (*http.Response, error) {
		if llmErr {
			return &http.Response{StatusCode: 500, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return respFn(r)
	})})

	assembler := NewRunContextAssembler(sm, projrepository.NewProjectRepository(db), cmm, emw, sumM, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), kbrepository.NewKnowledgeBaseRepository(db), skillSvc, fileSvc, llmSvc, spSvc, prefSvc, cli, pub)
	coord := NewSubagentRunCoordinator(db, rm, tcm, emw, subSvc, llmSvc, pub)
	sched := NewRunWorkerScheduler(props, rm, tcm, irm, sm, cmm, emw, llmSvc, cli, bridge, pub, rs, nil, assembler, coord)
	mpID := "mp1"

	// 1. Trigger compression + batchNeedsApproval (sandbox_execute + skill_execute)
	respFn = func(r *http.Request) (*http.Response, error) {
		bodyBytes, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(bodyBytes), `"stream":true`) {
			return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": []string{"application/json"}}, Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"Summary text"}}]}`))}, nil
		}
		return sseResponse(
			`{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_sbx","type":"function","function":{"name":"sandbox_execute","arguments":"{\"runtime\":\"bash\",\"script\":\"echo 1\"}"}},{"index":1,"id":"tc_sk","type":"function","function":{"name":"skill_execute","arguments":"{\"slug\":\"demo\",\"script_path\":\"scripts/a.py\"}"}}]}}]}`,
		), nil
	}
	runApp := &runentity.RunEntity{ID: "r_app", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1, InputFileIDs: typehandler.StringList{"f1"}}
	sched.executeRun(context.Background(), runApp)
	if runApp.Status != "waiting_for_approval" {
		t.Fatalf("expected waiting_for_approval, got %s", runApp.Status)
	}

	// 2. Resume with existingCalls: approved (sandbox hash OK + hash mismatch + unknown tool) + cancelled + answered input
	triggerTokens = 999999
	execMsgs = [][]driver.Value{
		{"em1", "s1", "r_res", "assistant", `[{"type":"tool_call","tool_call_id":"tc_ok","name":"sandbox_execute","arguments":{"runtime":"bash","script":"echo ok"}},{"type":"tool_call","tool_call_id":"tc_badhash","name":"sandbox_execute","arguments":{"runtime":"bash","script":"echo tampered"}}]`, nil, now},
		{"em2", "s1", "r_res", "tool", `[{"type":"text","text":"prior"}]`, "tc_prior", now},
	}
	okHash := common.SHA256HexString("echo ok")
	existingCalls = [][]driver.Value{
		{"rtc1", "r_res", "s1", "tc_ok", int64(1), toolrt.SandboxExecuteToolID, "builtin", "sandbox_execute", "approved", "em1", okHash, int64(1)},
		{"rtc2", "r_res", "s1", "tc_badhash", int64(2), toolrt.SandboxExecuteToolID, "builtin", "sandbox_execute", "approved", "em1", "wrong_hash", int64(1)},
		{"rtc3", "r_res", "s1", "tc_miss", int64(3), "missing_id", "builtin", "missing_tool", "approved", "em1", nil, int64(1)},
		{"rtc4", "r_res", "s1", "tc_rej", int64(4), toolrt.SandboxExecuteToolID, "builtin", "sandbox_execute", "cancelled", "em1", nil, int64(1)},
		{"rtc5", "r_res", "s1", "tc_in", int64(5), toolrt.RequestUserInputToolID, "builtin", "request_user_input", "waiting_input", "em1", nil, int64(1)},
	}
	respFn = func(*http.Request) (*http.Response, error) {
		return sseResponse(`{"choices":[{"delta":{"content":"Resumed final"}}]}`), nil
	}
	runRes := &runentity.RunEntity{ID: "r_res", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runRes)
	if runRes.Status != "completed" {
		t.Fatalf("expected resumed completed, got %s", runRes.Status)
	}
	existingCalls = nil
	execMsgs = nil

	// 3. dispatch_subagents inside executeRun (suspend parent)
	respFn = func(*http.Request) (*http.Response, error) {
		return sseResponse(`{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_sub","type":"function","function":{"name":"dispatch_subagents","arguments":"{\"tasks\":[{\"subagent_slug\":\"helper\",\"task\":\"do it\"}]}"}}]}}]}`), nil
	}
	runSub := &runentity.RunEntity{ID: "r_sub", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runSub)
	if runSub.Status != "waiting_for_subagents" {
		t.Fatalf("expected waiting_for_subagents, got %s", runSub.Status)
	}

	// 4. LLM error -> failRun
	llmErr = true
	runFail := &runentity.RunEntity{ID: "r_fail", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runFail)
	if runFail.Status != "failed" {
		t.Fatalf("expected failed, got %s", runFail.Status)
	}
}
