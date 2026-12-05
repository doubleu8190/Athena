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

	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type prcRes struct{ n int64 }

func (r prcRes) LastInsertId() (int64, error) { return 0, nil }
func (r prcRes) RowsAffected() (int64, error) { return r.n, nil }

type prcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *prcRows) Columns() []string { return r.cols }
func (r *prcRows) Close() error      { return nil }
func (r *prcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type prcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	prcOnce sync.Once
	prcMu   sync.Mutex
	prcHs   = map[string]*prcH{}
)

type prcDrv struct{}

func (d *prcDrv) Open(dsn string) (driver.Conn, error) {
	prcMu.Lock()
	h := prcHs[dsn]
	prcMu.Unlock()
	return &prcConn{h: h}, nil
}

type prcConn struct{ h *prcH }

func (c *prcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *prcConn) Close() error                        { return nil }
func (c *prcConn) Begin() (driver.Tx, error)           { return &prcTx{}, nil }
func (c *prcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &prcTx{}, nil
}
func (c *prcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return prcRes{n: 1}, nil
}
func (c *prcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &prcRows{}, nil
}

type prcTx struct{}

func (t *prcTx) Commit() error   { return nil }
func (t *prcTx) Rollback() error { return nil }

func TestPreferenceController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	prcOnce.Do(func() { sql.Register("pref_ctl_mock_pg", &prcDrv{}) })
	prcMu.Lock()
	prcHs[t.Name()] = &prcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &prcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &prcRows{cols: []string{"id", "status", "role", "created_at", "updated_at"}, data: [][]driver.Value{{"u1", "active", "member", now, now}}}, nil
			case strings.Contains(ql, "user_work_profiles"):
				return &prcRows{cols: []string{"user_id", "custom_instructions", "memory_enabled", "updated_at"}, data: [][]driver.Value{{"u1", "hi", true, now}}}, nil
			default:
				return &prcRows{cols: []string{"id", "user_id", "content", "source", "created_at", "updated_at"}, data: [][]driver.Value{{"m1", "u1", "mem", "manual", now, now}}}, nil
			}
		},
	}
	prcMu.Unlock()
	t.Cleanup(func() { prcMu.Lock(); delete(prcHs, t.Name()); prcMu.Unlock() })

	sqlDB, _ := sql.Open("pref_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	ctl := NewPreferenceController(prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), orgrepository.NewUserRepository(db)))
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
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/me/preferences", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}
	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1"}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodGet, "/api/v1/me/preferences", "", http.StatusOK},
		{http.MethodPut, "/api/v1/me/preferences", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/me/preferences", `{"custom_instructions":"Hi","memory_enabled":true}`, http.StatusOK},
		{http.MethodGet, "/api/v1/me/memories", "", http.StatusOK},
		{http.MethodPost, "/api/v1/me/memories", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/me/memories", `{"content":"Note 1"}`, http.StatusCreated},
		{http.MethodPatch, "/api/v1/me/memories/m1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/me/memories/m1", `{"content":"Note 2"}`, http.StatusOK},
		{http.MethodDelete, "/api/v1/me/memories/m1", "", http.StatusNoContent},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
