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
	projservice "athena-golang/src/project/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type pcRes struct{ n int64 }

func (r pcRes) LastInsertId() (int64, error) { return 0, nil }
func (r pcRes) RowsAffected() (int64, error) { return r.n, nil }

type pcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *pcRows) Columns() []string { return r.cols }
func (r *pcRows) Close() error      { return nil }
func (r *pcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type pcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	pcOnce sync.Once
	pcMu   sync.Mutex
	pcHs   = map[string]*pcH{}
)

type pcDrv struct{}

func (d *pcDrv) Open(dsn string) (driver.Conn, error) {
	pcMu.Lock()
	h := pcHs[dsn]
	pcMu.Unlock()
	return &pcConn{h: h}, nil
}

type pcConn struct{ h *pcH }

func (c *pcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *pcConn) Close() error                        { return nil }
func (c *pcConn) Begin() (driver.Tx, error)           { return &pcTx{}, nil }
func (c *pcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &pcTx{}, nil
}
func (c *pcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return pcRes{n: 1}, nil
}
func (c *pcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &pcRows{}, nil
}

type pcTx struct{}

func (t *pcTx) Commit() error   { return nil }
func (t *pcTx) Rollback() error { return nil }

func TestProjectController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	pcOnce.Do(func() { sql.Register("proj_ctl_mock_pg", &pcDrv{}) })
	pcMu.Lock()
	pcHs[t.Name()] = &pcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") && strings.Contains(ql, "sessions") {
				return &pcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			}
			if strings.Contains(ql, "count(*)") {
				return &pcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			}
			return &pcRows{
				cols: []string{"id", "owner_id", "name", "created_at", "updated_at"},
				data: [][]driver.Value{{"p1", "u1", "Proj", now, now}},
			}, nil
		},
	}
	pcMu.Unlock()
	t.Cleanup(func() { pcMu.Lock(); delete(pcHs, t.Name()); pcMu.Unlock() })

	sqlDB, _ := sql.Open("proj_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	ctl := NewProjectController(projservice.NewProjectService(db, projrepository.NewProjectRepository(db), sessrepository.NewSessionRepository(db)))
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
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/projects", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}

	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1"}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodPost, "/api/v1/projects", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/projects", `{"name":"Proj"}`, http.StatusCreated},
		{http.MethodGet, "/api/v1/projects?page=0", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/projects?page_size=200", "", http.StatusUnprocessableEntity},
		{http.MethodGet, "/api/v1/projects?page=1&page_size=10", "", http.StatusOK},
		{http.MethodGet, "/api/v1/projects/p1", "", http.StatusOK},
		{http.MethodPatch, "/api/v1/projects/p1", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/projects/p1", `{"name":"Proj2"}`, http.StatusOK},
		{http.MethodDelete, "/api/v1/projects/p1", "", http.StatusNoContent},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
