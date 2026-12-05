package service

import (
	"bufio"
	"context"
	"database/sql"
	"database/sql/driver"
	"encoding/json"
	"io"
	"net"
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

	"github.com/redis/go-redis/v9"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rsRT func(*http.Request) (*http.Response, error)

func (f rsRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func newPipeRedisForStream(t *testing.T, pubMsg string) *redis.Client {
	t.Helper()
	return redis.NewClient(&redis.Options{
		Addr:     "pipe:6379",
		Protocol: 2,
		Dialer: func(ctx context.Context, _, _ string) (net.Conn, error) {
			c1, c2 := net.Pipe()
			go func() {
				defer c2.Close()
				r := bufio.NewReader(c2)
				for {
					line, err := r.ReadString('\n')
					if err != nil {
						return
					}
					if strings.HasPrefix(line, "*") {
						var args []string
						n := 0
						for _, ch := range strings.TrimSpace(line[1:]) {
							n = n*10 + int(ch-'0')
						}
						for i := 0; i < n; i++ {
							_, _ = r.ReadString('\n')
							val, _ := r.ReadString('\n')
							args = append(args, strings.TrimRight(val, "\r\n"))
						}
						if len(args) == 0 {
							continue
						}
						cmd := strings.ToUpper(args[0])
						switch cmd {
						case "HELLO":
							_, _ = c2.Write([]byte("-ERR unknown command\r\n"))
						case "CLIENT":
							_, _ = c2.Write([]byte("+OK\r\n"))
						case "PUBLISH":
							_, _ = c2.Write([]byte(":1\r\n"))
						case "SUBSCRIBE":
							ch := args[1]
							_, _ = c2.Write([]byte("*3\r\n$9\r\nsubscribe\r\n$" + itoa(len(ch)) + "\r\n" + ch + "\r\n:1\r\n"))
							if pubMsg != "" {
								_, _ = c2.Write([]byte("*3\r\n$7\r\nmessage\r\n$" + itoa(len(ch)) + "\r\n" + ch + "\r\n$" + itoa(len(pubMsg)) + "\r\n" + pubMsg + "\r\n"))
							}
						default:
							_, _ = c2.Write([]byte("+OK\r\n"))
						}
					}
				}
			}()
			return c1, nil
		},
	})
}

func itoa(n int) string {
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

func TestRunServiceExtraBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	sealed, _ := cipher.Seal("mp1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-test"})

	runStatus := "running"
	idempHit := false
	childStatus := "waiting_for_approval"

	rsOnce.Do(func() { sql.Register("run_svc_mock_pg", &rsDrv{}) })
	rsMu.Lock()
	rsHs[t.Name()] = &rsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "returning event_sequence"):
				return &rsRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(5)}}}, nil
			case strings.Contains(ql, "returning next_sequence"):
				return &rsRows{cols: []string{"next_sequence"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &rsRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &rsRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"mp1"}}}, nil
			case strings.Contains(ql, "llm_default_model_profile"):
				return &rsRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "mp1"}}}, nil
			case strings.Contains(ql, "llm_model_profile_versions"):
				return &rsRows{
					cols: []string{"id", "name", "protocol", "model", "base_url", "api_key_ciphertext", "api_key_nonce", "api_key_key_version", "enabled", "supports_stream", "supports_tools", "context_window_tokens", "max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds", "max_concurrency", "tokenizer_encoding", "created_at", "updated_at"},
					data: [][]driver.Value{{"mp1", "GPT", "chat_completions", "gpt-4o", "https://api.example/v1", sealed.Ciphertext, sealed.Nonce, int64(1), true, true, true, int64(128000), int64(4096), int64(60), int64(300), int64(4), "cl100k_base", now, now}},
				}, nil
			case strings.Contains(ql, `from "users"`):
				return &rsRows{cols: []string{"id", "employee_no", "status"}, data: [][]driver.Value{{"u1", "E01", "active"}}}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &rsRows{
					cols: []string{"id", "display_name", "approval_summary_template", "input_schema_json", "parameter_labels_json"},
					data: [][]driver.Value{{"mcp_t1", "QueryDB", "Run {q}", `{"properties":{"operator_no":{"type":"string"},"q":{"type":"string"}}}`, `{"q":"查询"}`}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &rsRows{cols: []string{"id", "owner_id", "next_sequence", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", int64(1), now, now}}}, nil
			case strings.Contains(ql, "run_requests"):
				if !idempHit {
					return &rsRows{cols: []string{"id"}}, nil
				}
				return &rsRows{cols: []string{"id", "session_id", "owner_id", "idempotency_key", "request_fingerprint", "run_id", "created_at"}, data: [][]driver.Value{{"rq1", "s1", "u1", "k1", "other", "r1", now}}}, nil
			case strings.Contains(ql, "run_events"):
				return &rsRows{cols: []string{"id", "run_id", "session_id", "sequence", "type", "payload", "created_at"}, data: [][]driver.Value{{"e1", "r1", "s1", int64(1), "started", `{}`, now}}}, nil
			case strings.Contains(ql, "run_tool_calls"):
				return &rsRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status", "call_message_id", "requires_approval", "round"},
					data: [][]driver.Value{{"tc1", "r1", "s1", "call1", int64(1), "mcp_t1", "mcp", "mcp_query", "pending_approval", "em1", true, int64(1)}},
				}, nil
			case strings.Contains(ql, "execution_messages"):
				return &rsRows{
					cols: []string{"id", "session_id", "run_id", "role", "parts", "created_at"},
					data: [][]driver.Value{{"em1", "s1", "r1", "assistant", `[{"type":"tool_call","tool_call_id":"call1","arguments":"{\"q\":\"go\"}"}]`, now}},
				}, nil
			case strings.Contains(ql, "run_input_requests"):
				return &rsRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "created_at"}, data: [][]driver.Value{{"ir1", "sub_r1", "s1", "pending", "Sub Q?", now}}}, nil
			case strings.Contains(ql, "from runs") || strings.Contains(ql, `from "runs"`):
				if strings.Contains(ql, "parent_run_id") {
					return &rsRows{
						cols: []string{"id", "session_id", "owner_id", "status", "parent_run_id", "subagent_slug", "subagent_name", "created_at", "updated_at"},
						data: [][]driver.Value{
							{"sub_r1", "s1", "u1", childStatus, "r1", "helper", "Helper", now, now},
							{"sub_r2", "s1", "u1", "waiting_for_input", "r1", "helper2", "Helper2", now, now},
						},
					}, nil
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

	evBytes, _ := json.Marshal(runmodel.RunEventResponse{ID: "e2", RunID: "r1", Sequence: 2, Type: "completed", Payload: map[string]any{}})
	rdb := newPipeRedisForStream(t, string(evBytes))
	defer rdb.Close()

	pub := NewRunEventPublisher(db, rm, em, rdb)
	svc := NewRunService(db, rm, em, tcm, irm, rqm, sm, cmm, llmSvc, spSvc, pub)
	streamSvc := NewRunStreamService(svc, rdb)

	// Publish with Redis
	if _, err := pub.Publish(context.Background(), "r1", "s1", "text_delta", map[string]any{"text": "hi"}); err != nil {
		t.Fatalf("Publish with redis failed: %v", err)
	}

	// GetRun with child runs (waiting_for_approval + waiting_for_input) & MCP tool metadata + identity display
	if res, err := svc.GetRun("s1", "u1", "r1"); err != nil || len(res.SubagentTasks) != 2 || len(res.PendingSubagentApprovals) != 1 || len(res.PendingSubagentInputs) != 1 {
		t.Fatalf("GetRun child projections failed: tasks=%d app=%d in=%d err=%v", len(res.SubagentTasks), len(res.PendingSubagentApprovals), len(res.PendingSubagentInputs), err)
	}

	// GetToolCall with MCP metadata + identity display + string JSON args
	if tc, err := svc.GetToolCall("s1", "u1", "r1", "tc1"); err != nil || tc.DisplayName == nil || *tc.DisplayName != "QueryDB" {
		t.Fatalf("GetToolCall MCP meta failed: %+v %v", tc, err)
	}

	// CancelRun cancels children too
	if _, err := svc.CancelRun(context.Background(), "s1", "u1", "r1"); err != nil {
		t.Fatalf("CancelRun with children failed: %v", err)
	}

	// Idempotency conflict on CreateRun
	idempHit = true
	if _, err := svc.CreateRun("s1", "u1", "as1", "k1", &runmodel.RunSubmitRequest{Content: "hello"}); err == nil {
		t.Fatal("expected idempotency_conflict")
	}
	idempHit = false

	// StreamEvents with live Redis Pub/Sub message triggering terminal snapshot
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	gotCompleted := false
	_ = streamSvc.StreamEvents(ctx, "s1", "u1", "r1", 0, func(_, evType string, data []byte) error {
		if strings.Contains(string(data), "completed") {
			gotCompleted = true
			runStatus = "completed"
		}
		return nil
	})
	if !gotCompleted {
		t.Fatal("expected live pubsub completed event")
	}

	// AutoTitleService with mocked LLM client
	cli := llmclient.NewOpenAIStreamingClient(&http.Client{Transport: rsRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"《Go 单元测试指南》。"}}]}`)),
		}, nil
	})})
	at := NewAutoTitleService(sm, llmSvc, cli)
	at.GenerateAndApplyTitle(context.Background(), "u1", "s1", "mp1", "请教 Go 测试")
	at.ScheduleAutoTitleIfEmpty("u1", "s1", "mp1", "请教 Go 测试")
	time.Sleep(30 * time.Millisecond)
}
