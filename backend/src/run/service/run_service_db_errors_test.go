package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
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
	sessrepository "athena-golang/src/session/repository"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var (
	rsErrOnce sync.Once
	rsErrMu   sync.Mutex
	rsErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type rsErrDrv struct{}

func (d *rsErrDrv) Open(dsn string) (driver.Conn, error) {
	rsErrMu.Lock()
	fn := rsErrHs[dsn]
	rsErrMu.Unlock()
	return &rsErrConn{fn: fn}, nil
}

type rsErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *rsErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rsErrConn) Close() error                        { return nil }
func (c *rsErrConn) Begin() (driver.Tx, error)           { return &rsTx{}, nil }
func (c *rsErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rsTx{}, nil
}
func (c *rsErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return rsRes{n: 1}, nil
}
func (c *rsErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &rsRows{}, nil
}

func TestRunServiceDBErrorsAndEdges(t *testing.T) {
	rsErrOnce.Do(func() { sql.Register("run_svc_err2_pg", &rsErrDrv{}) })
	dbErr := errors.New("db boom")
	now := time.Now().UTC().Truncate(time.Second)
	mode := "err"

	rsErrMu.Lock()
	rsErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if mode == "cancel_queued" {
			if strings.Contains(ql, "returning event_sequence") {
				return &rsRows{cols: []string{"event_sequence"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			if strings.Contains(ql, "parent_run_id") {
				return &rsRows{
					cols: []string{"id", "session_id", "owner_id", "status", "parent_run_id", "created_at", "updated_at"},
					data: [][]driver.Value{
						{"ch1", "s1", "u1", "queued", "r1", now, now},
						{"ch2", "s1", "u1", "running", "r1", now, now},
					},
				}, nil
			}
			if strings.Contains(ql, `from "runs"`) || strings.Contains(ql, "from runs") {
				return &rsRows{
					cols: []string{"id", "session_id", "owner_id", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"r1", "s1", "u1", "queued", now, now}},
				}, nil
			}
		}
		if mode == "no_pending_input" {
			if strings.Contains(ql, `from "runs"`) || strings.Contains(ql, "from runs") {
				return &rsRows{
					cols: []string{"id", "session_id", "owner_id", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"r1", "s1", "u1", "waiting_for_input", now, now}},
				}, nil
			}
			return &rsRows{cols: []string{"id"}}, nil
		}
		return &rsRows{cols: []string{"id"}}, nil
	}
	rsErrMu.Unlock()
	t.Cleanup(func() { rsErrMu.Lock(); delete(rsErrHs, t.Name()); rsErrMu.Unlock() })

	sqlDB, _ := sql.Open("run_svc_err2_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	llmSvc := llmservice.NewModelProfileService(
		db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), nil,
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

	// DB error propagation
	if _, err := pub.Publish(context.Background(), "r1", "s1", "ev", nil); err == nil {
		t.Fatal("expected db err on Publish")
	}
	if err := rs.SaveRound("r1", 1, "   "); err != nil {
		t.Fatalf("expected nil on blank reasoning: %v", err)
	}
	if _, err := rs.ListReasoning("s1", "u1", "r1", 0); err == nil {
		t.Fatal("expected db err on ListReasoning")
	}
	if _, err := svc.ListRuns("s1", "u1", 0); err == nil {
		t.Fatal("expected db err on ListRuns")
	}
	if _, err := svc.GetRun("s1", "u1", "r1"); err == nil {
		t.Fatal("expected db err on GetRun")
	}
	rk := "k1"
	if _, err := svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &rk}); err == nil {
		t.Fatal("expected db err on RetryRun")
	}
	if _, err := svc.ListEvents("s1", "u1", "r1", 0, 999); err == nil {
		t.Fatal("expected db err on ListEvents")
	}
	if _, err := svc.ListToolCalls("s1", "u1", "r1"); err == nil {
		t.Fatal("expected db err on ListToolCalls")
	}
	if _, err := svc.GetToolCall("s1", "u1", "r1", "tc1"); err == nil {
		t.Fatal("expected db err on GetToolCall")
	}
	if _, err := svc.CancelRun(context.Background(), "s1", "u1", "r1"); err == nil {
		t.Fatal("expected db err on CancelRun")
	}
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "reject"}); err == nil {
		t.Fatal("expected db err on DecideToolApproval")
	}
	if _, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", nil); err == nil {
		t.Fatal("expected run_answer_empty")
	}
	if _, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "yes"}); err == nil {
		t.Fatal("expected db err on AnswerInputRequest")
	}

	// CancelRun on queued run with queued + running children
	mode = "cancel_queued"
	if res, err := svc.CancelRun(context.Background(), "s1", "u1", "r1"); err != nil || res.Status != "cancelled" {
		t.Fatalf("CancelRun queued failed: %+v %v", res, err)
	}

	// AnswerInputRequest when no pending request exists
	mode = "no_pending_input"
	if _, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "yes"}); err == nil {
		t.Fatal("expected no_pending_input_request")
	}

	// Empty (not found) branches
	mode = "empty"
	if _, err := rs.ListReasoning("s1", "u1", "r1", 0); err == nil {
		t.Fatal("expected run_not_found on ListReasoning")
	}
	if _, err := svc.CancelRun(context.Background(), "s1", "u1", "r1"); err == nil {
		t.Fatal("expected run_not_found on CancelRun")
	}
	if _, err := svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "approve"}); err == nil {
		t.Fatal("expected run_not_found on DecideToolApproval")
	}
	if _, err := svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "yes"}); err == nil {
		t.Fatal("expected run_not_found on AnswerInputRequest")
	}
}
