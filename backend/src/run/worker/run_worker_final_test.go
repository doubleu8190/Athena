package worker

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"io"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"
	"unsafe"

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
	llmmodel "athena-golang/src/llm/model"
	llmservice "athena-golang/src/llm/service"
	mcprepository "athena-golang/src/mcp/repository"
	msgentity "athena-golang/src/message/entity"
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

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rwS3RT func(*http.Request) (*http.Response, error)

func (f rwS3RT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func newMockObjectStorageForWorker(t *testing.T, objects map[string][]byte) *storage.ObjectStorageService {
	t.Helper()
	svc := storage.NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport: rwS3RT(func(r *http.Request) (*http.Response, error) {
			key := strings.TrimPrefix(strings.TrimPrefix(r.URL.Path, "/"), "test-bucket/")
			if r.Method == http.MethodHead && key == "" {
				return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(""))}, nil
			}
			data, ok := objects[key]
			if !ok {
				return &http.Response{StatusCode: 404, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(""))}, nil
			}
			h := http.Header{}
			h.Set("Content-Length", itoaWorker(len(data)))
			h.Set("Last-Modified", "Mon, 01 Jan 2026 00:00:00 GMT")
			h.Set("ETag", `"etag1"`)
			if r.Method == http.MethodHead {
				return &http.Response{StatusCode: 200, Header: h, ContentLength: int64(len(data)), Body: io.NopCloser(strings.NewReader(""))}, nil
			}
			return &http.Response{StatusCode: 200, Header: h, ContentLength: int64(len(data)), Body: io.NopCloser(bytes.NewReader(data))}, nil
		}),
	})
	if err != nil {
		t.Fatalf("minio.New: %v", err)
	}
	v := reflect.ValueOf(svc).Elem()
	cField := v.FieldByName("client")
	reflect.NewAt(cField.Type(), unsafe.Pointer(cField.UnsafeAddr())).Elem().Set(reflect.ValueOf(mc))
	vbField := v.FieldByName("verifiedBucket")
	reflect.NewAt(vbField.Type(), unsafe.Pointer(vbField.UnsafeAddr())).Elem().SetString("test-bucket")
	return svc
}

func itoaWorker(n int) string {
	if n == 0 {
		return "0"
	}
	var b []byte
	for n > 0 {
		b = append([]byte{byte('0' + n%10)}, b...)
		n /= 10
	}
	return string(b)
}

func TestRunContextAssemblerAndCoordinatorFinal(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	sealed, _ := cipher.Seal("mp1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-test"})

	childRows := [][]driver.Value{}
	parentStatus := "waiting_for_subagents"
	hasCompPrompt := true
	llmFail := false
	summaryInsertFail := false

	rwxOnce.Do(func() { sql.Register("run_worker_extra_mock_pg", &rwxDrv{}) })
	rwxMu.Lock()
	rwxHs[t.Name()] = &rwxH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rwRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rwRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rwRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "api_key_ciphertext", "api_key_nonce", "api_key_key_version", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", sealed.Ciphertext, sealed.Nonce, int64(1), true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, "system_prompt_settings") || strings.Contains(ql, "system_prompt_versions"):
				if !hasCompPrompt {
					return &rwRows{cols: []string{"id"}}, nil
				}
				return &rwRows{cols: []string{"id", "prompt_type", "content", "created_at"}, data: [][]driver.Value{{"sp1", "compression", "Summarize.", now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &rwRows{cols: []string{"id", "display_name", "email", "employee_no", "job_title", "role", "status"}, data: [][]driver.Value{{"u1", "Alice", "a@b.com", "E1", "SWE", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "user_departments"`):
				return &rwRows{cols: []string{"user_id", "department_id", "is_primary"}, data: [][]driver.Value{{"u1", "d1", false}, {"u1", "d2", true}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &rwRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d2", "Platform", "active"}}}, nil
			case strings.Contains(ql, `from "projects"`):
				return &rwRows{cols: []string{"id", "owner_id", "name", "instructions"}, data: [][]driver.Value{{"p1", "u1", "Proj", "Follow rules"}}}, nil
			case strings.Contains(ql, "session_files"):
				return &rwRows{
					cols: []string{"id", "session_id", "owner_id", "filename", "mime_type", "size_bytes", "object_key", "extraction_status", "created_at"},
					data: [][]driver.Value{{"f_img", "s1", "u1", "pic.png", "image/png", int64(8), "session-files/s1/f_img", "none", now}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rwRows{cols: []string{"id", "owner_id", "project_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", "p1", int64(2), now, now}}}, nil
			case strings.Contains(ql, `from "knowledge_bases"`):
				return &rwRows{cols: []string{"id", "name"}, data: [][]driver.Value{{"kb1", "Docs"}}}, nil
			case strings.Contains(ql, `from "subagents"`):
				return &rwRows{cols: []string{"id", "slug", "name", "description", "system_prompt", "enabled", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"sub1", "helper", "Helper", "D", "P", true, "company", now, now}}}, nil
			case strings.Contains(ql, `from "runs"`) || strings.Contains(ql, "from runs"):
				if strings.Contains(ql, "parent_run_id") {
					return &rwRows{
						cols: []string{"id", "session_id", "owner_id", "status", "parent_run_id", "parent_tool_call_id", "subagent_slug", "safe_error_code", "created_at", "updated_at"},
						data: childRows,
					}, nil
				}
				return &rwRows{
					cols: []string{"id", "session_id", "owner_id", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"parent1", "s1", "u1", parentStatus, now, now}},
				}, nil
			case strings.Contains(ql, `from "run_tool_calls"`):
				return &rwRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "status"},
					data: [][]driver.Value{{"ptc1", "parent1", "s1", "call_sub", "running"}},
				}, nil
			default:
				if summaryInsertFail && strings.Contains(ql, "session_context_summaries") {
					return nil, io.ErrUnexpectedEOF
				}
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
	sumM := runrepository.NewSessionContextSummaryRepository(db)
	pub := runservice.NewRunEventPublisher(db, rm, runrepository.NewRunEventRepository(db), nil)
	objStore := newMockObjectStorageForWorker(t, map[string][]byte{
		"session-files/s1/f_img": {0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a},
	})
	fileSvc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sm, objStore)
	skillSvc := skillservice.NewSkillService(db, skillrepository.NewSkillRepository(db), skillrepository.NewSkillVersionRepository(db), skillrepository.NewSkillExecutionRepository(db), accSvc, objStore)
	subSvc := subservice.NewSubagentService(db, subrepository.NewSubagentRepository(db), mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), llmrepository.NewLlmModelProfileVersionRepository(db), accSvc)

	cli := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: sseRT(func(*http.Request) (*http.Response, error) {
		if llmFail {
			return &http.Response{StatusCode: 500, Body: io.NopCloser(strings.NewReader("err"))}, nil
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"Merged summary"}}]}`)),
		}, nil
	})})

	assembler := NewRunContextAssembler(sm, projrepository.NewProjectRepository(db), cmm, emw, sumM, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), kbrepository.NewKnowledgeBaseRepository(db), skillSvc, fileSvc, llmSvc, spSvc, prefSvc, cli, pub)

	// 1. buildReferenceContext with project + user + dept + kb
	refCtx := assembler.buildReferenceContext(&runentity.RunEntity{ID: "r1", SessionID: "s1", OwnerID: "u1", KnowledgeBaseIDs: typehandler.StringList{"kb1"}})
	if !strings.Contains(refCtx, "Follow rules") || !strings.Contains(refCtx, "Platform") || !strings.Contains(refCtx, "Docs") {
		t.Fatalf("unexpected refCtx: %s", refCtx)
	}

	// 2. toChatMessage: inline PNG image + non-image file attachment
	richMsg := assembler.toChatMessage(context.Background(), "s1", "u1", msgentity.ConversationMessageEntity{
		Role: "user",
		Parts: typehandler.JSONList{
			"non-map-ignored",
			map[string]any{"type": "text", "text": "See image"},
			map[string]any{"type": "image", "file_id": "f_img", "mime_type": "image/png", "filename": "pic.png"},
			map[string]any{"type": "file", "file_id": "f_pdf", "media_type": "application/pdf", "filename": "doc.pdf"},
		},
	})
	if pts, ok := richMsg.Content.([]map[string]any); !ok || len(pts) != 3 {
		t.Fatalf("expected 3 rich parts (text + image_url + pdf hint), got %+v", richMsg.Content)
	}

	// 3. tryCompressHistory: missing compression prompt, LLM failure, prevSummary != nil
	run := &runentity.RunEntity{ID: "r1", SessionID: "s1", OwnerID: "u1", ExecutionEpoch: 1}
	prof := &llmmodel.RuntimeModelProfile{ID: "mp1", TokenizerEncoding: "cl100k_base"}
	hist := []msgentity.ConversationMessageEntity{
		{Sequence: 1, Role: "user", Parts: typehandler.JSONList{map[string]any{"type": "text", "text": "a"}}},
		{Sequence: 2, Role: "assistant", Parts: typehandler.JSONList{map[string]any{"type": "text", "text": "b"}}},
		{Sequence: 3, Role: "user", Parts: typehandler.JSONList{map[string]any{"type": "text", "text": "c"}}},
		{Sequence: 4, Role: "assistant", Parts: typehandler.JSONList{map[string]any{"type": "text", "text": "d"}}},
	}
	if assembler.tryCompressHistory(context.Background(), run, prof, "cp1", "mp1", 10, nil, hist[:2]) != nil {
		t.Fatal("expected nil when history <= minKeepRecentMessages")
	}
	hasCompPrompt = false
	if assembler.tryCompressHistory(context.Background(), run, prof, "cp1", "mp1", 10, nil, hist) != nil {
		t.Fatal("expected nil when compression prompt missing")
	}
	hasCompPrompt = true
	llmFail = true
	if assembler.tryCompressHistory(context.Background(), run, prof, "cp1", "mp1", 10, nil, hist) != nil {
		t.Fatal("expected nil when LLM fails")
	}
	llmFail = false
	prevSum := &runentity.SessionContextSummaryEntity{ID: "scs0", SummaryText: "Old summary"}
	if got := assembler.tryCompressHistory(context.Background(), run, prof, "cp1", "mp1", 10, prevSum, hist); got == nil || got.ParentSummaryID == nil {
		t.Fatalf("expected compressed summary with parent, got %+v", got)
	}

	// 4. SubagentRunCoordinator error branches & OnSubRunTerminal
	coord := NewSubagentRunCoordinator(db, rm, tcm, emw, subSvc, llmSvc, pub)
	pid := "root1"
	tcRec := &runentity.RunToolCallEntity{ID: "ptc1", ToolCallID: "call_sub"}
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "r1", ParentRunID: &pid}, tcRec, nil); ok || !strings.Contains(out, "nested_subagent_forbidden") {
		t.Fatalf("expected nested_subagent_forbidden, got %v %s", ok, out)
	}
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "r1"}, tcRec, map[string]any{}); ok || !strings.Contains(out, "subagent_tasks_empty") {
		t.Fatalf("expected subagent_tasks_empty, got %v %s", ok, out)
	}
	nine := make([]any, 9)
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "r1"}, tcRec, map[string]any{"tasks": nine}); ok || !strings.Contains(out, "subagent_round_limit_exceeded") {
		t.Fatalf("expected subagent_round_limit_exceeded, got %v %s", ok, out)
	}
	// >20 total children
	childRows = make([][]driver.Value, 20)
	for i := range childRows {
		childRows[i] = []driver.Value{"c", "s1", "u1", "completed", "parent1", "ptc1", "helper", nil, now, now}
	}
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "parent1", OwnerID: "u1"}, tcRec, map[string]any{"tasks": []any{map[string]any{"subagent_slug": "helper", "task": "x"}}}); ok || !strings.Contains(out, "subagent_total_limit_exceeded") {
		t.Fatalf("expected subagent_total_limit_exceeded, got %v %s", ok, out)
	}
	childRows = nil
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "parent1", OwnerID: "u1"}, tcRec, map[string]any{"tasks": []any{"bad"}}); ok || !strings.Contains(out, "subagent_task_invalid") {
		t.Fatalf("expected subagent_task_invalid, got %v %s", ok, out)
	}
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "parent1", OwnerID: "u1"}, tcRec, map[string]any{"tasks": []any{map[string]any{"subagent_slug": "", "task": ""}}}); ok || !strings.Contains(out, "subagent_task_invalid") {
		t.Fatalf("expected subagent_task_invalid empty, got %v %s", ok, out)
	}
	if ok, out := coord.DispatchAndSuspendParent(context.Background(), &runentity.RunEntity{ID: "parent1", OwnerID: "u1"}, tcRec, map[string]any{"tasks": []any{map[string]any{"subagent_slug": "unknown", "task": "do"}}}); ok || !strings.Contains(out, "subagent_not_found") {
		t.Fatalf("expected subagent_not_found, got %v %s", ok, out)
	}

	// OnSubRunTerminal: nil, partial terminal, all terminal (completed + failed child)
	coord.OnSubRunTerminal(context.Background(), nil, "completed", "", nil)
	parentID := "parent1"
	ptcID := "ptc1"
	slug := "helper"
	errCode := "llm_error"
	childRows = [][]driver.Value{
		{"sub_r1", "s1", "u1", "completed", "parent1", "ptc1", "helper", nil, now, now},
		{"sub_r2", "s1", "u1", "running", "parent1", "ptc1", "helper", nil, now, now},
	}
	coord.OnSubRunTerminal(context.Background(), &runentity.RunEntity{ID: "sub_r1", SessionID: "s1", ParentRunID: &parentID, ParentToolCallID: &ptcID, SubagentSlug: &slug}, "completed", "Done!", nil)

	childRows = [][]driver.Value{
		{"sub_r1", "s1", "u1", "completed", "parent1", "ptc1", "helper", nil, now, now},
		{"sub_r2", "s1", "u1", "failed", "parent1", "ptc1", "helper", "llm_error", now, now},
	}
	coord.OnSubRunTerminal(context.Background(), &runentity.RunEntity{ID: "sub_r1", SessionID: "s1", ParentRunID: &parentID, ParentToolCallID: &ptcID, SubagentSlug: &slug}, "completed", "Done!", &errCode)

	// 5. RunWorkerScheduler nil-props defaults + dispatch_subagents immediate error + unknown tool + autoTitle
	nilSched := NewRunWorkerScheduler(nil, rm, tcm, runrepository.NewRunInputRequestRepository(db), sm, cmm, emw, llmSvc, cli, nil, pub, nil, nil, assembler, coord)
	if nilSched.maxToolRounds() != 12 || nilSched.toolConcurrency() != 4 {
		t.Fatalf("unexpected default rounds/concurrency: %d %d", nilSched.maxToolRounds(), nilSched.toolConcurrency())
	}

	props := &config.AthenaProperties{}
	bridge := toolrt.NewAthenaToolExecutionBridge(props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, nil, nil, nil, fileSvc, prefSvc, skillSvc, nil, sandbox.NewSandboxToolExecutor(rwFakeSandbox{}, sandbox.NewSandboxWorkspaceService(fileSvc, props), props), nil)
	callIdx := 0
	cli2 := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: sseRT(func(*http.Request) (*http.Response, error) {
		callIdx++
		if callIdx == 1 {
			return sseResponse(`{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_badsub","type":"function","function":{"name":"dispatch_subagents","arguments":"{}"}},{"index":1,"id":"tc_unk","type":"function","function":{"name":"no_such_tool","arguments":"{}"}}]}}]}`), nil
		}
		return sseResponse(`{"choices":[{"delta":{"content":"All done"}}]}`), nil
	})})
	autoTitle := runservice.NewAutoTitleService(sm, llmSvc, cli2)
	sched := NewRunWorkerScheduler(props, rm, tcm, runrepository.NewRunInputRequestRepository(db), sm, cmm, emw, llmSvc, cli2, bridge, pub, runservice.NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db)), autoTitle, assembler, coord)
	mpID := "mp1"
	runFinal := &runentity.RunEntity{ID: "r_fin", SessionID: "s1", OwnerID: "u1", Status: "running", ModelConfigVersionID: &mpID, ExecutionEpoch: 1}
	sched.executeRun(context.Background(), runFinal)
	if runFinal.Status != "completed" {
		t.Fatalf("expected completed after bad subagent & unknown tool, got %s", runFinal.Status)
	}
}
