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

	projrepository "athena-golang/src/project/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"
	sessservice "athena-golang/src/session/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type scRes struct{ n int64 }

func (r scRes) LastInsertId() (int64, error) { return 0, nil }
func (r scRes) RowsAffected() (int64, error) { return r.n, nil }

type scRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *scRows) Columns() []string { return r.cols }
func (r *scRows) Close() error      { return nil }
func (r *scRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type scH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	scOnce sync.Once
	scMu   sync.Mutex
	scHs   = map[string]*scH{}
)

type scDrv struct{}

func (d *scDrv) Open(dsn string) (driver.Conn, error) {
	scMu.Lock()
	h := scHs[dsn]
	scMu.Unlock()
	return &scConn{h: h}, nil
}

type scConn struct{ h *scH }

func (c *scConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *scConn) Close() error                        { return nil }
func (c *scConn) Begin() (driver.Tx, error)           { return &scTx{}, nil }
func (c *scConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &scTx{}, nil
}
func (c *scConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return scRes{n: 1}, nil
}
func (c *scConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &scRows{}, nil
}

type scTx struct{}

func (t *scTx) Commit() error   { return nil }
func (t *scTx) Rollback() error { return nil }

func TestSessionController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	scOnce.Do(func() { sql.Register("sess_ctl_mock_pg", &scDrv{}) })
	scMu.Lock()
	scHs[t.Name()] = &scH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "from runs") {
				return &scRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			}
			if strings.Contains(ql, "count(*)") {
				return &scRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			return &scRows{
				cols: []string{"id", "owner_id", "title", "last_message_sequence", "created_at", "updated_at"},
				data: [][]driver.Value{{"s1", "u1", "Chat", int64(0), now, now}},
			}, nil
		},
	}
	scMu.Unlock()
	t.Cleanup(func() { scMu.Lock(); delete(scHs, t.Name()); scMu.Unlock() })

	sqlDB, _ := sql.Open("sess_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	ctl := NewSessionController(sessservice.NewSessionService(db, sessrepository.NewSessionRepository(db), projrepository.NewProjectRepository(db)))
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
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}

	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1"}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodPost, "/api/v1/sessions", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/sessions", `{"title":"Chat"}`, http.StatusCreated},
		{http.MethodGet, "/api/v1/sessions?page=0", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/sessions?page_size=200", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/sessions?page=1&page_size=10", "", http.StatusOK},
		{http.MethodGet, "/api/v1/sessions/s1", "", http.StatusOK},
		{http.MethodPatch, "/api/v1/sessions/s1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/sessions/s1", `{"title":"Chat2"}`, http.StatusOK},
		{http.MethodDelete, "/api/v1/sessions/s1", "", http.StatusNoContent},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
