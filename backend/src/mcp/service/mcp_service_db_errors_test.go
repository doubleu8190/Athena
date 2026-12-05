package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	mcprepository "athena-golang/src/mcp/repository"
	mcpmodel "athena-golang/src/mcp/model"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

var (
	msErrOnce sync.Once
	msErrMu   sync.Mutex
	msErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type msErrDrv struct{}

func (d *msErrDrv) Open(dsn string) (driver.Conn, error) {
	msErrMu.Lock()
	fn := msErrHs[dsn]
	msErrMu.Unlock()
	return &msErrConn{fn: fn}, nil
}

type msErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *msErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *msErrConn) Close() error                        { return nil }
func (c *msErrConn) Begin() (driver.Tx, error)           { return &msTx{}, nil }
func (c *msErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &msTx{}, nil
}
func (c *msErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return msRes{n: 1}, nil
}
func (c *msErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &msRows{}, nil
}

func TestMcpServiceDBErrorsAndNotFound(t *testing.T) {
	msErrOnce.Do(func() { sql.Register("mcp_svc_err2_pg", &msErrDrv{}) })
	dbErr := errors.New("db boom")
	now := time.Now().UTC().Truncate(time.Second)
	mode := "err"

	msErrMu.Lock()
	msErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		switch mode {
		case "err":
			return nil, dbErr
		case "empty":
			return &msRows{cols: []string{"id"}}, nil
		case "http_no_cipher":
			if isExec {
				return nil, nil
			}
			return &msRows{
				cols: []string{"id", "name", "transport", "config_json", "config_version", "enabled", "visibility_scope", "created_at", "updated_at"},
				data: [][]driver.Value{{"s1", "H", "streamable_http", `{"url":"https://mcp.local/v1"}`, int64(1), true, "company", now, now}},
			}, nil
		default:
			return &msRows{cols: []string{"id"}}, nil
		}
	}
	msErrMu.Unlock()
	t.Cleanup(func() { msErrMu.Lock(); delete(msErrHs, t.Name()); msErrMu.Unlock() })

	sqlDB, _ := sql.Open("mcp_svc_err2_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	tc := makeMockMcpHTTPTransport([]map[string]any{
		{"name": "t1", "description": "d", "inputSchema": map[string]any{"type": "object"}},
	})
	svc := NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, tc, nil)
	actor := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	en := true

	// DB error propagation
	if _, err := svc.ListServers(actor, nil); err == nil {
		t.Fatal("expected db err on ListServers")
	}
	if _, err := svc.GetServer(actor, "s1"); err == nil {
		t.Fatal("expected db err on GetServer")
	}
	if _, err := svc.UpdateServer(context.Background(), actor, "s1", &mcpmodel.McpServerUpdateRequest{}); err == nil {
		t.Fatal("expected db err on UpdateServer")
	}
	if _, err := svc.SetEnabled(actor, "s1", &en); err == nil {
		t.Fatal("expected db err on SetEnabled")
	}
	if _, err := svc.Rediscover(context.Background(), actor, "s1"); err == nil {
		t.Fatal("expected db err on Rediscover")
	}
	if err := svc.DeleteServer(actor, "s1"); err == nil {
		t.Fatal("expected db err on DeleteServer")
	}
	if _, err := svc.ListServerTools(actor, "s1"); err == nil {
		t.Fatal("expected db err on ListServerTools")
	}

	// Not found branches
	mode = "empty"
	if _, err := svc.UpdateServer(context.Background(), actor, "s1", &mcpmodel.McpServerUpdateRequest{}); err == nil {
		t.Fatal("expected not found on UpdateServer")
	}
	if _, err := svc.SetEnabled(actor, "s1", &en); err == nil {
		t.Fatal("expected not found on SetEnabled")
	}
	if _, err := svc.Rediscover(context.Background(), actor, "s1"); err == nil {
		t.Fatal("expected not found on Rediscover")
	}
	if err := svc.DeleteServer(actor, "s1"); err == nil {
		t.Fatal("expected not found on DeleteServer")
	}
	if _, err := svc.ListServerTools(actor, "s1"); err == nil {
		t.Fatal("expected not found on ListServerTools")
	}

	// UpdateServer with nil cipher & new headers -> mcp_secret_key_missing
	mode = "http_no_cipher"
	if _, err := svc.UpdateServer(context.Background(), actor, "s1", &mcpmodel.McpServerUpdateRequest{
		Headers: map[string]string{"X-Key": "secret"},
	}); err == nil {
		t.Fatal("expected mcp_secret_key_missing on UpdateServer")
	}
}
