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

	msgrepository "athena-golang/src/message/repository"
	sessrepository "athena-golang/src/session/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type mgsRes struct{ n int64 }

func (r mgsRes) LastInsertId() (int64, error) { return 0, nil }
func (r mgsRes) RowsAffected() (int64, error) { return r.n, nil }

type mgsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mgsRows) Columns() []string { return r.cols }
func (r *mgsRows) Close() error      { return nil }
func (r *mgsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mgsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	mgsOnce sync.Once
	mgsMu   sync.Mutex
	mgsHs   = map[string]*mgsH{}
)

type mgsDrv struct{}

func (d *mgsDrv) Open(dsn string) (driver.Conn, error) {
	mgsMu.Lock()
	h := mgsHs[dsn]
	mgsMu.Unlock()
	return &mgsConn{h: h}, nil
}

type mgsConn struct{ h *mgsH }

func (c *mgsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mgsConn) Close() error                        { return nil }
func (c *mgsConn) Begin() (driver.Tx, error)           { return &mgsTx{}, nil }
func (c *mgsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mgsTx{}, nil
}
func (c *mgsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return mgsRes{n: 1}, nil
}
func (c *mgsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &mgsRows{}, nil
}

type mgsTx struct{}

func (t *mgsTx) Commit() error   { return nil }
func (t *mgsTx) Rollback() error { return nil }

func TestMessageServiceAndWriter(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sessFound := true
	mgsOnce.Do(func() { sql.Register("msg_svc_mock_pg", &mgsDrv{}) })
	mgsMu.Lock()
	mgsHs[t.Name()] = &mgsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "coalesce(max(sequence)"):
				return &mgsRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				if !sessFound {
					return &mgsRows{cols: []string{"id"}}, nil
				}
				return &mgsRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			case strings.Contains(ql, "execution_messages"):
				return &mgsRows{cols: []string{"id", "session_id", "run_id", "sequence", "role", "created_at"}, data: [][]driver.Value{{"e1", "s1", "r1", int64(1), "assistant", now}}}, nil
			default:
				return &mgsRows{
					cols: []string{"id", "session_id", "role", "status", "sequence", "created_at", "has_reasoning"},
					data: [][]driver.Value{
						{"m2", "s1", "assistant", "completed", int64(2), now, true},
						{"m1", "s1", "user", "completed", int64(1), now, false},
					},
				}, nil
			}
		},
	}
	mgsMu.Unlock()
	t.Cleanup(func() { mgsMu.Lock(); delete(mgsHs, t.Name()); mgsMu.Unlock() })

	sqlDB, _ := sql.Open("msg_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	svc := NewMessageService(msgrepository.NewConversationMessageRepository(db), sessrepository.NewSessionRepository(db))
	if _, err := svc.ListConversation("", "u1", nil, 10); err == nil {
		t.Fatalf("expected invalid session id")
	}
	if _, err := svc.ListConversation("s1", "", nil, 10); err == nil {
		t.Fatalf("expected invalid viewer id")
	}
	if _, err := svc.ListConversation("s1", "u1", nil, 0); err == nil {
		t.Fatalf("expected invalid pagination")
	}
	badBefore := int64(0)
	if _, err := svc.ListConversation("s1", "u1", &badBefore, 10); err == nil {
		t.Fatalf("expected invalid before_sequence")
	}
	// limit=1 with 2 returned rows -> hasMore=true, NextBeforeSequence=2
	res, err := svc.ListConversation("s1", "u1", nil, 1)
	if err != nil || len(res.Items) != 1 || res.NextBeforeSequence == nil || *res.NextBeforeSequence != 2 {
		t.Fatalf("ListConversation failed: %+v %v", res, err)
	}
	sessFound = false
	if _, err := svc.ListConversation("s1", "u1", nil, 10); err == nil {
		t.Fatalf("expected session_not_found")
	}

	// ExecutionMessageWriter
	w := NewExecutionMessageWriter(db, msgrepository.NewExecutionMessageRepository(db))
	if id, err := w.WriteText("s1", "r1", "assistant", "hello", &now); err != nil || id == "" {
		t.Fatalf("WriteText failed: %q %v", id, err)
	}
	if id, err := w.WriteToolResult("e2", "", "r1", "tc1", "ok", nil); err != nil || id != "e2" {
		t.Fatalf("WriteToolResult failed: %q %v", id, err)
	}
	if rows, err := w.ListByRunID("r1"); err != nil || len(rows) != 1 {
		t.Fatalf("ListByRunID failed: %v", err)
	}
}
