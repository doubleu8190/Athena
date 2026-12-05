package repository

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

	"athena-golang/src/run/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type rmRes struct{ n int64 }

func (r rmRes) LastInsertId() (int64, error) { return 0, nil }
func (r rmRes) RowsAffected() (int64, error) { return r.n, nil }

type rmRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *rmRows) Columns() []string { return r.cols }
func (r *rmRows) Close() error      { return nil }
func (r *rmRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type rmH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	rmOnce sync.Once
	rmMu   sync.Mutex
	rmHs   = map[string]*rmH{}
)

type rmDrv struct{}

func (d *rmDrv) Open(dsn string) (driver.Conn, error) {
	rmMu.Lock()
	h := rmHs[dsn]
	rmMu.Unlock()
	return &rmConn{h: h}, nil
}

type rmConn struct{ h *rmH }

func (c *rmConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *rmConn) Close() error                        { return nil }
func (c *rmConn) Begin() (driver.Tx, error)           { return &rmTx{}, nil }
func (c *rmConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &rmTx{}, nil
}
func (c *rmConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return rmRes{n: 1}, nil
}
func (c *rmConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &rmRows{}, nil
}

type rmTx struct{}

func (t *rmTx) Commit() error   { return nil }
func (t *rmTx) Rollback() error { return nil }

func TestRunRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true

	rmOnce.Do(func() { sql.Register("run_repository_mock_pg", &rmDrv{}) })
	rmMu.Lock()
	rmHs[t.Name()] = &rmH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &rmRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "run_events"):
				return &rmRows{cols: []string{"id", "run_id", "session_id", "sequence", "type", "created_at"}, data: [][]driver.Value{{"e1", "r1", "s1", int64(1), "started", now}}}, nil
			case strings.Contains(ql, "run_tool_calls"):
				if !found {
					return &rmRows{cols: []string{"id"}}, nil
				}
				return &rmRows{cols: []string{"id", "run_id", "session_id", "tool_call_id", "ordinal", "tool_id", "tool_kind", "model_name", "status"}, data: [][]driver.Value{{"tc1", "r1", "s1", "call1", int64(1), "t1", "builtin", "echo", "completed"}}}, nil
			case strings.Contains(ql, "run_input_requests"):
				if !found {
					return &rmRows{cols: []string{"id"}}, nil
				}
				return &rmRows{cols: []string{"id", "run_id", "session_id", "status", "prompt", "created_at"}, data: [][]driver.Value{{"ir1", "r1", "s1", "pending", "Q?", now}}}, nil
			case strings.Contains(ql, "run_requests"):
				if !found {
					return &rmRows{cols: []string{"id"}}, nil
				}
				return &rmRows{cols: []string{"id", "owner_id", "session_id", "operation", "request_id", "fingerprint", "result", "created_at"}, data: [][]driver.Value{{"rq1", "u1", "s1", "submit", "k1", "fp", `{"run_id":"r1"}`, now}}}, nil
			case strings.Contains(ql, "session_context_summaries"):
				if !found {
					return &rmRows{cols: []string{"id"}}, nil
				}
				return &rmRows{cols: []string{"id", "session_id", "owner_id", "covered_through_sequence", "text", "created_at"}, data: [][]driver.Value{{"scs1", "s1", "u1", int64(5), "summary", now}}}, nil
			case strings.Contains(ql, "run_reasoning_rounds") && !strings.Contains(ql, "from runs"):
				return &rmRows{cols: []string{"run_id", "round_no", "text", "created_at"}, data: [][]driver.Value{{"r1", int64(1), "thinking", now}}}, nil
			case strings.Contains(ql, "from runs") || strings.Contains(ql, `from "runs"`):
				if !found {
					return &rmRows{cols: []string{"id"}}, nil
				}
				return &rmRows{cols: []string{"id", "session_id", "owner_id", "status", "execution_epoch", "created_at", "updated_at", "has_reasoning"}, data: [][]driver.Value{{"r1", "s1", "u1", "queued", int64(1), now, now, true}}}, nil
			default:
				return &rmRows{}, nil
			}
		},
	}
	rmMu.Unlock()
	t.Cleanup(func() { rmMu.Lock(); delete(rmHs, t.Name()); rmMu.Unlock() })

	sqlDB, _ := sql.Open("run_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	rm := NewRunRepository(db).WithDB(db)
	r := &entity.RunEntity{ID: "r1", SessionID: "s1", OwnerID: "u1", Status: "queued", ExecutionEpoch: 1, CreatedAt: now, UpdatedAt: now}
	_ = rm.Insert(r)
	_ = rm.UpdateByID(r)
	if got, err := rm.SelectByID("r1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if got, err := rm.SelectByIDAndSessionAndOwner("r1", "s1", "u1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if got, err := rm.SelectByIDForUpdate("r1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if got, err := rm.SelectByIDAndSessionAndOwnerForUpdate("r1", "s1", "u1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if got, err := rm.SelectLatestMainRun("s1", "u1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if list, err := rm.ListBySession("s1", "u1", 10); err != nil || len(list) != 1 {
		t.Fatal(err)
	}
	if claimed, err := rm.ClaimNextQueued("w1", now.Add(time.Minute), now); err != nil || claimed == nil {
		t.Fatal(err)
	}
	if cancelled, err := rm.IsCancelRequested("r1"); err != nil || !cancelled {
		t.Fatal(err)
	}
	if err := rm.RenewLease("r1", "w1", now.Add(time.Minute), now); err != nil {
		t.Fatal(err)
	}
	if n, err := rm.ReclaimExpiredLeases(now); err != nil || n != 1 {
		t.Fatal(err)
	}
	if ok, err := rm.UpdateByIDWithEpoch(r); err != nil || !ok {
		t.Fatal(err)
	}
	if ch, err := rm.ListChildrenByParentRunID("r1"); err != nil || len(ch) != 1 {
		t.Fatal(err)
	}
	if ch, err := rm.ListChildrenByParentRunIDForUpdate("r1"); err != nil || len(ch) != 1 {
		t.Fatal(err)
	}

	em := NewRunEventRepository(db).WithDB(db)
	_ = em.Insert(&entity.RunEventEntity{ID: "e1", RunID: "r1", SessionID: "s1", Sequence: 1, Type: "started", CreatedAt: now})
	if evs, err := em.ListAfterSequence("r1", 0, 10); err != nil || len(evs) != 1 {
		t.Fatal(err)
	}

	tcm := NewRunToolCallRepository(db).WithDB(db)
	tc := &entity.RunToolCallEntity{ID: "tc1", RunID: "r1", SessionID: "s1", ToolCallID: "call1", Ordinal: 1, Status: "completed"}
	_ = tcm.Insert(tc)
	_ = tcm.UpdateByID(tc)
	if list, err := tcm.ListByRunID("r1"); err != nil || len(list) != 1 {
		t.Fatal(err)
	}
	if got, err := tcm.SelectByIDAndRun("tc1", "r1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if cnt, err := tcm.CountUnknownCalls("r1"); err != nil || cnt != 1 {
		t.Fatal(err)
	}

	irm := NewRunInputRequestRepository(db).WithDB(db)
	ir := &entity.RunInputRequestEntity{ID: "ir1", RunID: "r1", SessionID: "s1", Status: "pending", Prompt: "Q?", CreatedAt: now}
	_ = irm.Insert(ir)
	_ = irm.UpdateByID(ir)
	if got, err := irm.SelectPendingByRunID("r1"); err != nil || got == nil {
		t.Fatal(err)
	}
	if list, err := irm.ListAnsweredByRunID("r1"); err != nil || len(list) != 1 {
		t.Fatal(err)
	}

	rqm := NewRunRequestRepository(db).WithDB(db)
	_ = rqm.Insert(&entity.RunRequestEntity{ID: "rq1", OwnerID: "u1", SessionID: "s1", Operation: "submit", RequestID: "k1", Fingerprint: "fp", Result: `{"run_id":"r1"}`, CreatedAt: now})
	if got, err := rqm.FindByIdempotency("s1", "u1", "submit", "k1"); err != nil || got == nil {
		t.Fatal(err)
	}

	sm := NewSessionContextSummaryRepository(db)
	_ = sm.Insert(&entity.SessionContextSummaryEntity{ID: "scs1", SessionID: "s1", OwnerID: "u1", ThroughSequence: 5, SummaryText: "sum", CreatedAt: now})
	if got, err := sm.SelectLatestBySessionID("s1"); err != nil || got == nil {
		t.Fatal(err)
	}

	rrm := NewRunReasoningRepository(db)
	_ = rrm.UpsertRound("r1", 1, "thinking", now)
	if list, err := rrm.ListByRunID("r1"); err != nil || len(list) != 1 {
		t.Fatal(err)
	}
	if list, err := rrm.ListAfterRound("r1", 0); err != nil || len(list) != 1 {
		t.Fatal(err)
	}

	// Not-found branches
	found = false
	if r, _ := rm.SelectByID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.SelectByIDAndSessionAndOwner("x", "s1", "u1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.SelectByIDForUpdate("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.SelectByIDAndSessionAndOwnerForUpdate("x", "s1", "u1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.SelectLatestMainRun("s1", "u1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rm.ClaimNextQueued("w1", now, now); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := tcm.SelectByIDAndRun("x", "r1"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := irm.SelectPendingByRunID("x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := rqm.FindByIdempotency("s1", "u1", "submit", "x"); r != nil {
		t.Fatal("expected nil")
	}
	if r, _ := sm.SelectLatestBySessionID("x"); r != nil {
		t.Fatal("expected nil")
	}
}
