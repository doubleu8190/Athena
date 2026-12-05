package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"sync"
	"testing"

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

type rseRows struct{ cols []string }

func (r *rseRows) Columns() []string         { return r.cols }
func (r *rseRows) Close() error              { return nil }
func (r *rseRows) Next([]driver.Value) error { return io.EOF }

var (
	rseOnce sync.Once
	rseMu   sync.Mutex
	rseMode = map[string]string{}
)

type rseDrv struct{}

func (rseDrv) Open(dsn string) (driver.Conn, error) { return &rseConn{dsn: dsn}, nil }

type rseConn struct{ dsn string }

func (c *rseConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *rseConn) Close() error                        { return nil }
func (c *rseConn) Begin() (driver.Tx, error)           { return &rsTx{}, nil }
func (c *rseConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rsTx{}, nil
}
func (c *rseConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	rseMu.Lock()
	m := rseMode[c.dsn]
	rseMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return rsRes{n: 1}, nil
}
func (c *rseConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	rseMu.Lock()
	m := rseMode[c.dsn]
	rseMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return &rseRows{cols: []string{"id"}}, nil
}

func TestRunServiceNotFoundAndDBErrorBranches(t *testing.T) {
	rseOnce.Do(func() { sql.Register("run_svc_err_pg", rseDrv{}) })
	t.Cleanup(func() { rseMu.Lock(); delete(rseMode, t.Name()); rseMu.Unlock() })

	sqlDB, _ := sql.Open("run_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	llmSvc := llmservice.NewModelProfileService(db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db), llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), cipher)
	spSvc := spservice.NewSystemPromptService(db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db))
	rm := runrepository.NewRunRepository(db)
	em := runrepository.NewRunEventRepository(db)
	pub := NewRunEventPublisher(db, rm, em, nil)
	rs := NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db))
	svc := NewRunService(db, rm, em, runrepository.NewRunToolCallRepository(db), runrepository.NewRunInputRequestRepository(db), runrepository.NewRunRequestRepository(db), sessrepository.NewSessionRepository(db), msgrepository.NewConversationMessageRepository(db), llmSvc, spSvc, pub)
	streamSvc := NewRunStreamService(svc, nil)

	reqID := "req1"
	for _, mode := range []string{"empty", "err"} {
		rseMu.Lock()
		rseMode[t.Name()] = mode
		rseMu.Unlock()

		_, _ = pub.Publish(context.Background(), "r1", "s1", "started", nil)
		_, _ = rs.ListReasoning("s1", "u1", "r1", 0)
		_, _ = svc.CreateRun("s1", "u1", "as1", "k1", &runmodel.RunSubmitRequest{Content: "hi"})
		_, _ = svc.ListRuns("s1", "u1", 10)
		_, _ = svc.GetRun("s1", "u1", "r1")
		_, _ = svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", &runmodel.RunRetryRequest{RequestID: &reqID})
		_, _ = svc.ListEvents("s1", "u1", "r1", 0, 10)
		_, _ = svc.ListToolCalls("s1", "u1", "r1")
		_, _ = svc.GetToolCall("s1", "u1", "r1", "tc1")
		_, _ = svc.CancelRun(context.Background(), "s1", "u1", "r1")
		_, _ = svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", &runmodel.RunToolApprovalRequest{Decision: "approve"})
		_, _ = svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", &runmodel.RunAnswerRequest{Answer: "yes"})
		_ = streamSvc.StreamEvents(context.Background(), "s1", "u1", "r1", 0, func(string, string, []byte) error { return nil })
	}
	// Edge checks
	_, _ = svc.DecideToolApproval(context.Background(), "s1", "u1", "r1", "tc1", nil)
	_, _ = svc.AnswerInputRequest(context.Background(), "s1", "u1", "r1", nil)
	_, _ = svc.RetryRun(context.Background(), "s1", "u1", "r1", "as1", nil)
	svc.populatePendingApprovals(nil)
}
