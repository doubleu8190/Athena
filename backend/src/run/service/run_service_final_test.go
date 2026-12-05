package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	llmclient "athena-golang/src/llm/client"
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

func TestRunServiceCreateRetryApprovalAndAutoTitleFinal(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	sealed, _ := cipher.Seal("mp1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-test"})

	activeCount := int64(0)
	unknownCalls := int64(0)
	runStatus := "failed"
	latestRunID := "r1"
	idempFP := ""
	idempHit := false
	tcStatus := "pending_approval"
	tcArgs := `{"script":"echo 1"}`
	tcHash := common.SHA256HexString("echo 1")
	listRunsExtra := false

	rsOnce.Do(func() { sql.Register("run_svc_mock_pg", &rsDrv{}) })
	rsMu.Lock()
	rsHs[t.Name()] = &rsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rsRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rsRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "count(*)") && strings.Contains(ql, "run_tool_calls"):
				return &rsRows{cols: []string{"count"}, data: [][]driver.Value{{unknownCalls}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &rsRows{cols: []string{"count"}, data: [][]driver.Value{{activeCount}}}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &rsRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"mp1"}}}, nil
			case strings.Contains(ql, "llm_default_model_profile"):
				return &rsRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "mp1"}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rsRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "api_key_ciphertext", "api_key_nonce", "api_key_key_version", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", sealed.Ciphertext, sealed.Nonce, int64(1), true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rsRows{cols: []string{"id", "owner_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", int64(1), now, now}}}, nil
			case strings.Contains(ql, "run_requests"):
				if !idempHit {
					return &rsRows{cols: []string{"id"}}, nil
				}
				return &rsRows{cols: []string{"id", "owner_id", "session_id", "operation", "request_id", "fingerprint", "result", "created_at"}, data: [][]driver.Value{{"rq1", "u1", "s1", "submit", "k1", idempFP, `{"run_id":"r1"}`, now}}}, nil
			case strings.Contains(ql, "run_tool_calls"):
				return &rsRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "call_message_id", "requires_approval", "approved_payload_sha256", "round"},
					data: [][]driver.Value{{"tc1", "r1", "s1", "call1", int64(1), "sandbox_execute", "builtin", "sandbox_execute", tcStatus, "em1", true, tcHash, int64(1)}},
				}, nil
			case strings.Contains(ql, "execution_messages"):
				return &rsRows{
					cols: []string{"id", "session_id", "run_id", "role", "parts", "created_at"},
					data: [][]driver.Value{{"em1", "s1", "r1", "assistant", `[{"type":"tool_call","tool_call_id":"call1","arguments":` + tcArgs + `}]`, now}},
				}, nil
			case strings.Contains(ql, `from "runs"`) || strings.Contains(ql, "from runs"):
				if listRunsExtra {
					return &rsRows{
						cols: []string{"id", "session_id", "owner_id", "status", "model_config_version_id", "execution_epoch", "created_at", "updated_at"},
						data: [][]driver.Value{
							{"r1", "s1", "u1", "completed", "mp1", int64(1), now, now},
							{"r2", "s1", "u1", "completed", "mp1", int64(1), now.Add(-time.Second), now.Add(-time.Second)},
						},
					}, nil
				}
				if strings.Contains(ql, "order by created_at desc") {
					return &rsRows{
						cols: []string{"id", "session_id", "owner_id", "status", "model_config_version_id", "execution_epoch", "created_at", "updated_at"},
						data: [][]driver.Value{{latestRunID, "s1", "u1", runStatus, "mp1", int64(1), now, now}},
					}, nil
				}
				return &rsRows{
					cols: []string{"id", "session_id", "owner_id", "status", "model_config_version_id", "execution_epoch", "created_at", "updated_at"},
					data: [][]driver.Value{{"r1", "s1", "u1", runStatus, "mp1", int64(1), now, now}},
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
	svc := NewRunService(db, rm, em, tcm, irm, rqm, sm, cmm, llmSvc, spSvc, pub)

	// 1. CreateRun: empty content, active run conflict, Parts input + RequestID fallback
	if _, err := svc.CreateRun("s1", "u1", "as1", "", &runmodel.RunSubmitRequest{}); err == nil {
		t.Fatal("expected run_input_empty")
	}
	activeCount = 1
	if _, err := svc.CreateRun("s1", "u1", "as1", "", &runmodel.RunSubmitRequest{Content: "hi"}); err == nil {
		t.Fatal("expected session_has_active_run")
	}
	activeCount = 0
	reqID := "req_fallback_1"
	res, err := svc.CreateRun("s1", "u1", "as1", "", &runmodel.RunSubmitRequest{
		RequestID: &reqID,
		Parts: []any{
			map[string]any{"type": "text", "text": "hello"},
			map[string]any{"type": "file", "file_id": "f1"},
		},
	})
	if err != nil || res.ID == "" {
		t.Fatalf("CreateRun with Parts failed: %v", err)
	}

	// Idempotency replay (exact matching fingerprint)
	fpPayload, _ := json.Marshal(map[string]any{
		"input":              "hi",
		"parts":              []any(nil),
		"model_profile_id":   "",
		"input_file_ids":     []string(nil),
		"knowledge_base_ids": []string(nil),
	})
	idempFP = common.SHA256HexString("create|s1|" + string(fpPayload))
	idempHit = true
	if replay, err := svc.CreateRun("s1", "u1", "as1", "k1", &runmodel.RunSubmitRequest{Content: "hi"}); err != nil || !replay.Replayed {
		t.Fatalf("CreateRun idempotency replay failed: %+v %v", replay, err)
	}
	idempHit = false

	// 2. RetryRun: invalid req, idempotency replay, conflict, not_latest, not_failed, active_run, unknown calls, happy path
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", nil); err == nil {
		t.Fatal("expected run_input_invalid")
	}
	rk := "retry_k1"
	idempFP = common.SHA256HexString("retry|r1|false")
	idempHit = true
	if rep, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err != nil || !rep.Replayed {
		t.Fatalf("RetryRun replay failed: %+v %v", rep, err)
	}
	idempFP = "different"
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected retry idempotency_conflict")
	}
	idempHit = false

	latestRunID = "r_other"
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected run_not_latest")
	}
	latestRunID = "r1"
	runStatus = "completed"
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected run_not_failed")
	}
	runStatus = "failed"
	activeCount = 1
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected session_has_active_run on retry")
	}
	activeCount = 0
	unknownCalls = 1
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected tool_retry_confirmation_required")
	}
	unknownCalls = 0
	mpID := "mp1"
	if ret, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk, ModelProfileID: &mpID, ConfirmUnknown: true}); err != nil || ret.ID == "" {
		t.Fatalf("RetryRun failed: %v", err)
	}

	// 3. ListRuns with NextCursor
	listRunsExtra = true
	if lr, err := svc.ListRuns("s1", "u1", 1); err != nil || lr.NextCursor == nil {
		t.Fatalf("ListRuns pagination failed: %+v %v", lr, err)
	}
	listRunsExtra = false

	// 4. DecideToolApproval payload mismatch & invalid decision & nil req
	runStatus = "waiting_for_approval"
	badHash := "deadbeef"
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", nil); err == nil {
		t.Fatal("expected approval_decision_invalid on nil")
	}
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{
		Decision:             "approve",
		ExpectedScriptSHA256: &badHash,
	}); err == nil {
		t.Fatal("expected approval_payload_mismatch")
	}
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{
		Decision: "maybe",
	}); err == nil {
		t.Fatal("expected invalid decision error")
	}

	// 5. AutoTitleService edge cases
	cliErr := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: rsRT(func(*http.Request) (*http.Response, error) {
		return nil, errors.New("llm down")
	})})
	at := NewAutoTitleService(sm, llmSvc, cliErr)
	at.GenerateAndApplyTitle(context.Background(), "u1", "s1", "mp1", "这是一个用于测试降级标题生成的超长消息内容超过二十四个字符看看是否会被正确截断")
	at.GenerateAndApplyTitle(context.Background(), "u1", "s1", "missing_mp", "短消息")
	at.ScheduleAutoTitleIfEmpty("", "", "", "")

	if SanitizeGeneratedTitle("   ") != "" {
		t.Fatal("expected empty")
	}
	if SanitizeGeneratedTitle("\x01\x02") != "" {
		t.Fatal("expected empty for control chars")
	}
	if SanitizeGeneratedTitle(`"《"`) != "" {
		t.Fatal("expected empty for quotes only")
	}
	if got := SanitizeGeneratedTitle("「这是一个非常长的测试标题，包含超过二十个汉字并且末尾带标点。」"); len([]rune(got)) > AutoTitleMaxChars {
		t.Fatalf("expected truncated <= %d, got %q", AutoTitleMaxChars, got)
	}
	if FallbackTitleFromMessage("   ") != "" || FallbackTitleFromMessage("\x01") != "" {
		t.Fatal("expected empty fallback")
	}
}
