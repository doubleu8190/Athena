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

	"athena-golang/src/message/entity"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type mgRes struct{ n int64 }

func (r mgRes) LastInsertId() (int64, error) { return 0, nil }
func (r mgRes) RowsAffected() (int64, error) { return r.n, nil }

type mgRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mgRows) Columns() []string { return r.cols }
func (r *mgRows) Close() error      { return nil }
func (r *mgRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mgH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	mgOnce sync.Once
	mgMu   sync.Mutex
	mgHs   = map[string]*mgH{}
)

type mgDrv struct{}

func (d *mgDrv) Open(dsn string) (driver.Conn, error) {
	mgMu.Lock()
	h := mgHs[dsn]
	mgMu.Unlock()
	return &mgConn{h: h}, nil
}

type mgConn struct{ h *mgH }

func (c *mgConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mgConn) Close() error                        { return nil }
func (c *mgConn) Begin() (driver.Tx, error)           { return &mgTx{}, nil }
func (c *mgConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mgTx{}, nil
}
func (c *mgConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return mgRes{n: 1}, nil
}
func (c *mgConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &mgRows{}, nil
}

type mgTx struct{}

func (t *mgTx) Commit() error   { return nil }
func (t *mgTx) Rollback() error { return nil }

func TestMessageRepositories(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	found := true
	mgOnce.Do(func() { sql.Register("msg_repository_mock_pg", &mgDrv{}) })
	mgMu.Lock()
	mgHs[t.Name()] = &mgH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "coalesce(max(sequence)") {
				return &mgRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(4)}}}, nil
			}
			if !found {
				return &mgRows{cols: []string{"id"}}, nil
			}
			if strings.Contains(ql, "execution_messages") {
				return &mgRows{
					cols: []string{"id", "session_id", "run_id", "thread_id", "sequence", "role", "created_at"},
					data: [][]driver.Value{{"e1", "s1", "r1", "r1", int64(1), "assistant", now}},
				}, nil
			}
			return &mgRows{
				cols: []string{"id", "session_id", "role", "status", "sequence", "created_at", "has_reasoning"},
				data: [][]driver.Value{{"m1", "s1", "user", "completed", int64(1), now, false}},
			}, nil
		},
	}
	mgMu.Unlock()
	t.Cleanup(func() { mgMu.Lock(); delete(mgHs, t.Name()); mgMu.Unlock() })
	sqlDB, _ := sql.Open("msg_repository_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	cm := NewConversationMessageRepository(db).WithDB(db)
	_ = cm.Insert(&entity.ConversationMessageEntity{ID: "m1", SessionID: "s1", CreatedAt: now})
	_ = cm.UpdateByID(&entity.ConversationMessageEntity{ID: "m1", SessionID: "s1", CreatedAt: now})
	if r, err := cm.SelectByID("m1"); err != nil || r == nil {
		t.Fatalf("SelectByID: %v", err)
	}
	before := int64(10)
	if rows, err := cm.ListMainRunMessages("s1", &before, 5); err != nil || len(rows) != 1 {
		t.Fatalf("ListMainRunMessages: %v", err)
	}
	if rows, err := cm.ListBySessionAfterSequence("s1", 0); err != nil || len(rows) != 1 {
		t.Fatalf("ListBySessionAfterSequence: %v", err)
	}

	em := NewExecutionMessageRepository(db).WithDB(db)
	_ = em.Insert(&entity.ExecutionMessageEntity{ID: "e1", SessionID: "s1", RunID: "r1", CreatedAt: now})
	_ = em.AdvisoryLockSessionExecutionSequence("k")
	if maxSeq, err := em.SelectMaxSequenceBySessionID("s1"); err != nil || maxSeq != 4 {
		t.Fatalf("SelectMaxSequenceBySessionID: %d %v", maxSeq, err)
	}
	if rows, err := em.ListByRunID("r1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByRunID: %v", err)
	}

	found = false
	if r, err := cm.SelectByID("x"); err != nil || r != nil {
		t.Fatalf("expected nil")
	}
}
