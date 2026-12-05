package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type osyncRes struct{ n int64 }

func (r osyncRes) LastInsertId() (int64, error) { return 0, nil }
func (r osyncRes) RowsAffected() (int64, error) { return r.n, nil }

type osyncRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *osyncRows) Columns() []string { return r.cols }
func (r *osyncRows) Close() error      { return nil }
func (r *osyncRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type osyncH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	osyncOnce sync.Once
	osyncMu   sync.Mutex
	osyncHs   = map[string]*osyncH{}
)

type osyncDrv struct{}

func (d *osyncDrv) Open(dsn string) (driver.Conn, error) {
	osyncMu.Lock()
	h := osyncHs[dsn]
	osyncMu.Unlock()
	return &osyncConn{h: h}, nil
}

type osyncConn struct{ h *osyncH }

func (c *osyncConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *osyncConn) Close() error                        { return nil }
func (c *osyncConn) Begin() (driver.Tx, error)           { return &osyncTx{}, nil }
func (c *osyncConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &osyncTx{}, nil
}
func (c *osyncConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return osyncRes{n: 1}, nil
}
func (c *osyncConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &osyncRows{}, nil
}

type osyncTx struct{}

func (t *osyncTx) Commit() error   { return nil }
func (t *osyncTx) Rollback() error { return nil }

type feishuRT func(*http.Request) (*http.Response, error)

func (f feishuRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func setFeishuTransport(t *testing.T, fc *orgclient.FeishuClient, rt http.RoundTripper) {
	t.Helper()
	v := reflect.ValueOf(fc).Elem().FieldByName("httpClient")
	cli := &http.Client{Transport: rt}
	reflect.NewAt(v.Type(), unsafe.Pointer(v.UnsafeAddr())).Elem().Set(reflect.ValueOf(cli))
}

func TestOrgServiceDoSyncFromFeishu(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	osyncOnce.Do(func() { sql.Register("org_sync_mock_pg", &osyncDrv{}) })
	osyncMu.Lock()
	osyncHs[t.Name()] = &osyncH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				return &osyncRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &osyncRows{
					cols: []string{"id", "external_id", "name", "path", "status", "created_at", "updated_at"},
					data: [][]driver.Value{
						{"dept_keep", "od_root", "Root Old", "/dept_keep/", "active", now, now},
						{"dept_old", "od_gone", "Gone Dept", "/dept_old/", "active", now, now},
					},
				}, nil
			case strings.Contains(ql, `from "users"`):
				if strings.Contains(ql, `where id =`) || strings.Contains(ql, `"id" =`) {
					return &osyncRows{cols: []string{"id", "role", "status", "auth_provider"}, data: [][]driver.Value{{"admin1", "super_admin", "active", "local"}}}, nil
				}
				return &osyncRows{
					cols: []string{"id", "email", "display_name", "status", "role", "auth_provider", "external_union_id", "external_open_id", "created_at", "updated_at"},
					data: [][]driver.Value{
						{"u_exist", "old@co.com", "Alice", "active", "member", "feishu", "un_1", "ou_1", now, now},
						{"u_depart", "dep@co.com", "Bob", "active", "member", "feishu", "un_dep", "ou_dep", now, now},
						{"u_local", "local@co.com", "Local", "active", "super_admin", "local", "un_local", "ou_local", now, now},
					},
				}, nil
			default:
				return &osyncRows{}, nil
			}
		},
	}
	osyncMu.Unlock()
	t.Cleanup(func() { osyncMu.Lock(); delete(osyncHs, t.Name()); osyncMu.Unlock() })

	sqlDB, _ := sql.Open("org_sync_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	fc := orgclient.NewFeishuClient(config.FeishuProperties{
		Enabled:     true,
		AppID:       "cli_test",
		AppSecret:   strings.Repeat("s", 12),
		RedirectURI: "https://app.local/cb",
		BaseURL:     "https://feishu.local",
	})
	emptyDepts := false
	emptyEmps := false
	setFeishuTransport(t, fc, feishuRT(func(r *http.Request) (*http.Response, error) {
		p := r.URL.Path
		var body string
		switch {
		case strings.Contains(p, "tenant_access_token"):
			body = `{"code":0,"tenant_access_token":"tok","expire":7200}`
		case strings.Contains(p, "/contact/v3/departments"):
			if emptyDepts {
				body = `{"code":0,"data":{"has_more":false,"items":[]}}`
			} else {
				body = `{"code":0,"data":{"has_more":false,"items":[
					{"open_department_id":"od_root","parent_department_id":"0","name":"Root","order":"1","status":{"is_deleted":false}},
					{"open_department_id":"od_sub","parent_department_id":"od_root","name":"Sub","order":"2","status":{"is_deleted":false}}
				]}}`
			}
		case strings.Contains(p, "/contact/v3/users/find_by_department"):
			if emptyEmps {
				body = `{"code":0,"data":{"has_more":false,"items":[]}}`
			} else if r.URL.Query().Get("department_id") == "od_root" {
				body = `{"code":0,"data":{"has_more":false,"items":[
					{"union_id":"un_1","open_id":"ou_1","name":"Alice Updated","email":"alice@co.com","employee_no":"E1","job_title":"Eng","avatar":{"avatar_origin":"https://img/a"},"department_ids":["od_root","od_sub"],"status":{"is_activated":true,"is_resigned":false,"is_frozen":false}},
					{"union_id":"un_new","open_id":"ou_new","name":"Carol","email":"carol@co.com","employee_no":"E2","department_ids":["od_sub"],"status":{"is_activated":true,"is_resigned":false,"is_frozen":false}},
					{"union_id":"un_local","open_id":"ou_local","name":"Local","status":{"is_activated":true}},
					{"union_id":"un_dep","open_id":"ou_dep","name":"Bob","status":{"is_activated":true,"is_resigned":true}}
				]}}`
			} else {
				body = `{"code":0,"data":{"has_more":false,"items":[]}}`
			}
		default:
			body = `{"code":0,"data":{}}`
		}
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": []string{"application/json"}}, Body: io.NopCloser(strings.NewReader(body))}, nil
	}))

	svc := NewOrgService(
		db,
		orgrepository.NewUserRepository(db),
		orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db),
		authrepository.NewAuthSessionRepository(db),
		fc,
	)

	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	res, err := svc.SyncFromFeishu(actor)
	if err != nil {
		t.Fatalf("SyncFromFeishu failed: %v", err)
	}
	if res.DepartmentsUpserted != 2 || res.DepartmentsArchived != 1 || res.UsersUpserted != 2 || res.UsersDisabled != 1 {
		t.Fatalf("unexpected sync summary: %+v", res)
	}

	// Empty remote departments guard
	emptyDepts = true
	if _, err := svc.SyncFromFeishuSystem(); err == nil {
		t.Fatal("expected empty_remote_departments")
	}
	emptyDepts = false

	// Empty remote employees guard
	emptyEmps = true
	if _, err := svc.SyncFromFeishuSystem(); err == nil {
		t.Fatal("expected empty_remote_employees")
	}
}
