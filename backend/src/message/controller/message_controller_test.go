package controller

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	msgrepository "athena-golang/src/message/repository"
	msgservice "athena-golang/src/message/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type mgcRes struct{ n int64 }

func (r mgcRes) LastInsertId() (int64, error) { return 0, nil }
func (r mgcRes) RowsAffected() (int64, error) { return r.n, nil }

type mgcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *mgcRows) Columns() []string { return r.cols }
func (r *mgcRows) Close() error      { return nil }
func (r *mgcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type mgcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	mgcOnce sync.Once
	mgcMu   sync.Mutex
	mgcHs   = map[string]*mgcH{}
)

type mgcDrv struct{}

func (d *mgcDrv) Open(dsn string) (driver.Conn, error) {
	mgcMu.Lock()
	h := mgcHs[dsn]
	mgcMu.Unlock()
	return &mgcConn{h: h}, nil
}

type mgcConn struct{ h *mgcH }

func (c *mgcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *mgcConn) Close() error                        { return nil }
func (c *mgcConn) Begin() (driver.Tx, error)           { return &mgcTx{}, nil }
func (c *mgcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mgcTx{}, nil
}
func (c *mgcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return mgcRes{n: 1}, nil
}
func (c *mgcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &mgcRows{}, nil
}

type mgcTx struct{}

func (t *mgcTx) Commit() error   { return nil }
func (t *mgcTx) Rollback() error { return nil }

func TestMessageController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	mgcOnce.Do(func() { sql.Register("msg_ctl_mock_pg", &mgcDrv{}) })
	mgcMu.Lock()
	mgcHs[t.Name()] = &mgcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			if strings.Contains(strings.ToLower(q), `from "sessions"`) {
				return &mgcRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			}
			return &mgcRows{cols: []string{"id", "session_id", "role", "status", "sequence", "created_at"}, data: [][]driver.Value{{"m1", "s1", "user", "completed", int64(1), now}}}, nil
		},
	}
	mgcMu.Unlock()
	t.Cleanup(func() { mgcMu.Lock(); delete(mgcHs, t.Name()); mgcMu.Unlock() })

	sqlDB, _ := sql.Open("msg_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	ctl := NewMessageController(msgservice.NewMessageService(msgrepository.NewConversationMessageRepository(db), sessrepository.NewSessionRepository(db)))
	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions/s1/messages", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}
	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1"}}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions/s1/messages?before_sequence=0", nil))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad before_sequence: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions/s1/messages?limit=0", nil))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad limit: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions/s1/messages?before_sequence=5&limit=10", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("list messages: %d %s", w.Code, w.Body.String())
	}
}
