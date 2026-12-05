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

	authrepository "athena-golang/src/auth/repository"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type ocRes struct{ n int64 }

func (r ocRes) LastInsertId() (int64, error) { return 0, nil }
func (r ocRes) RowsAffected() (int64, error) { return r.n, nil }

type ocRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *ocRows) Columns() []string { return r.cols }
func (r *ocRows) Close() error      { return nil }
func (r *ocRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type ocHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	ocOnce sync.Once
	ocMu   sync.Mutex
	ocHs   = map[string]*ocHandler{}
)

type ocDrv struct{}

func (d *ocDrv) Open(dsn string) (driver.Conn, error) {
	ocMu.Lock()
	h := ocHs[dsn]
	ocMu.Unlock()
	return &ocConn{h: h}, nil
}

type ocConn struct{ h *ocHandler }

func (c *ocConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *ocConn) Close() error                        { return nil }
func (c *ocConn) Begin() (driver.Tx, error)           { return &ocTx{}, nil }
func (c *ocConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &ocTx{}, nil
}
func (c *ocConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return ocRes{n: 1}, nil
}
func (c *ocConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &ocRows{}, nil
}

type ocTx struct{}

func (t *ocTx) Commit() error   { return nil }
func (t *ocTx) Rollback() error { return nil }

func TestOrgController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	ocOnce.Do(func() { sql.Register("org_ctl_mock_pg", &ocDrv{}) })
	ocMu.Lock()
	ocHs[t.Name()] = &ocHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &ocRows{cols: []string{"count"}, data: [][]driver.Value{{int64(2)}}}, nil
			}
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				return &ocRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}},
				}, nil
			case strings.Contains(ql, `from "users"`):
				return &ocRows{
					cols: []string{"id", "email", "display_name", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "a@b.c", "Admin", "active", "super_admin", "local", now, now}},
				}, nil
			case strings.Contains(ql, `from "departments"`):
				return &ocRows{
					cols: []string{"id", "external_id", "name", "path", "status", "created_at", "updated_at"},
					data: [][]driver.Value{{"d1", "ext1", "Eng", "/d1/", "active", now, now}},
				}, nil
			default:
				return &ocRows{}, nil
			}
		},
	}
	ocMu.Unlock()
	t.Cleanup(func() { ocMu.Lock(); delete(ocHs, t.Name()); ocMu.Unlock() })

	sqlDB, _ := sql.Open("org_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := orgservice.NewOrgService(
		db,
		orgrepository.NewUserRepository(db),
		orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db),
		authrepository.NewAuthSessionRepository(db),
		nil,
	)
	ctl := NewOrgController(svc)

	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	// Unauthenticated -> 401
	for _, tc := range []struct{ m, p string }{
		{http.MethodGet, "/api/v1/admin/org/departments"},
		{http.MethodGet, "/api/v1/admin/org/users"},
		{http.MethodPut, "/api/v1/admin/org/users/u1/role"},
		{http.MethodPut, "/api/v1/admin/org/users/u1/status"},
		{http.MethodPost, "/api/v1/admin/org/sync"},
	} {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, nil))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("unauth %s %s: %d", tc.m, tc.p, w.Code)
		}
	}

	authCtx = &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/org/departments?include_archived=true", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("departments: %d %s", w.Code, w.Body.String())
	}

	// ListUsers validation errors & success
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/org/users?page=0", nil))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad page: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/org/users?page_size=200", nil))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad page_size: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/admin/org/users?page=1&page_size=10", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("list users: %d %s", w.Code, w.Body.String())
	}

	// UpdateUserRole
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPut, "/api/v1/admin/org/users/u1/role", strings.NewReader("{bad")))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad role json: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPut, "/api/v1/admin/org/users/u1/role", strings.NewReader(`{"role":"member"}`)))
	if w.Code != http.StatusOK {
		t.Fatalf("update role: %d %s", w.Code, w.Body.String())
	}

	// UpdateUserStatus
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPut, "/api/v1/admin/org/users/u1/status", strings.NewReader("{bad")))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad status json: %d", w.Code)
	}
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPut, "/api/v1/admin/org/users/u1/status", strings.NewReader(`{"status":"active"}`)))
	if w.Code != http.StatusOK {
		t.Fatalf("update status: %d %s", w.Code, w.Body.String())
	}

	// SyncFromFeishu (disabled -> 409)
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/admin/org/sync", nil))
	if w.Code != http.StatusConflict {
		t.Fatalf("sync disabled: %d", w.Code)
	}
}
