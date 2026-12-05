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

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	mcpclient "athena-golang/src/mcp/client"
	mcprepository "athena-golang/src/mcp/repository"
	mcpmodel "athena-golang/src/mcp/model"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type mcpErrRows struct{ cols []string }

func (r *mcpErrRows) Columns() []string         { return r.cols }
func (r *mcpErrRows) Close() error              { return nil }
func (r *mcpErrRows) Next([]driver.Value) error { return io.EOF }

var (
	mcpSvcErrOnce sync.Once
	mcpSvcErrMu   sync.Mutex
	mcpSvcErrMode = map[string]string{}
)

type mcpSvcErrDrv struct{}

func (mcpSvcErrDrv) Open(dsn string) (driver.Conn, error) { return &mcpSvcErrConn{dsn: dsn}, nil }

type mcpSvcErrConn struct{ dsn string }

func (c *mcpSvcErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *mcpSvcErrConn) Close() error                        { return nil }
func (c *mcpSvcErrConn) Begin() (driver.Tx, error)           { return &mcpSvcErrTx{}, nil }
func (c *mcpSvcErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &mcpSvcErrTx{}, nil
}
func (c *mcpSvcErrConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	mcpSvcErrMu.Lock()
	m := mcpSvcErrMode[c.dsn]
	mcpSvcErrMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return mcpErrRes{n: 1}, nil
}
func (c *mcpSvcErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	mcpSvcErrMu.Lock()
	m := mcpSvcErrMode[c.dsn]
	mcpSvcErrMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	if strings.Contains(strings.ToLower(q), `from "users"`) {
		return &mcpUserRows{done: false}, nil
	}
	return &mcpErrRows{cols: []string{"id"}}, nil
}

type mcpErrRes struct{ n int64 }

func (mcpErrRes) LastInsertId() (int64, error) { return 0, nil }
func (r mcpErrRes) RowsAffected() (int64, error) {
	return r.n, nil
}

type mcpSvcErrTx struct{}

func (mcpSvcErrTx) Commit() error   { return nil }
func (mcpSvcErrTx) Rollback() error { return nil }

type mcpUserRows struct{ done bool }

func (r *mcpUserRows) Columns() []string { return []string{"id", "role", "status"} }
func (r *mcpUserRows) Close() error      { return nil }
func (r *mcpUserRows) Next(dest []driver.Value) error {
	if r.done {
		return io.EOF
	}
	r.done = true
	dest[0], dest[1], dest[2] = "admin1", "super_admin", "active"
	return nil
}

func TestMcpServiceNotFoundAndErrorBranches(t *testing.T) {
	mcpSvcErrOnce.Do(func() { sql.Register("mcp_svc_err_pg", mcpSvcErrDrv{}) })
	t.Cleanup(func() { mcpSvcErrMu.Lock(); delete(mcpSvcErrMode, t.Name()); mcpSvcErrMu.Unlock() })

	sqlDB, _ := sql.Open("mcp_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	accSvc := accservice.NewAccessPolicyService(db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	svc := NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, mcpclient.NewMcpTransportClient(config.MCPProperties{}), cipher)

	admin := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	member := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}

	// Forbidden checks
	tr := true
	_, _ = svc.RegisterMcp(context.Background(), member, nil)
	_, _ = svc.ListServers(member, nil)
	_, _ = svc.GetServer(member, "srv1")
	_, _ = svc.UpdateServer(context.Background(), member, "srv1", nil)
	_, _ = svc.SetEnabled(member, "srv1", &tr)
	_, _ = svc.Rediscover(context.Background(), member, "srv1")
	_ = svc.DeleteServer(member, "srv1")
	_, _ = svc.ListServerTools(member, "srv1")

	// Nil / invalid requests
	_, _ = svc.RegisterMcp(context.Background(), admin, nil)
	_, _ = svc.RegisterMcp(context.Background(), admin, &mcpmodel.McpServerCreateRequest{Name: " ", Transport: "stdio"})
	_, _ = svc.RegisterMcp(context.Background(), admin, &mcpmodel.McpServerCreateRequest{Name: "S", Transport: "invalid"})
	_, _ = svc.RegisterMcp(context.Background(), admin, &mcpmodel.McpServerCreateRequest{Name: "S", Transport: "stdio", VisibilityScope: "invalid"})
	_, _ = svc.UpdateServer(context.Background(), admin, "srv1", nil)

	for _, mode := range []string{"empty", "err"} {
		mcpSvcErrMu.Lock()
		mcpSvcErrMode[t.Name()] = mode
		mcpSvcErrMu.Unlock()

		_, _ = svc.ListServers(admin, nil)
		_, _ = svc.GetServer(admin, "srv1")
		_, _ = svc.UpdateServer(context.Background(), admin, "srv1", &mcpmodel.McpServerUpdateRequest{})
		_, _ = svc.SetEnabled(admin, "srv1", &tr)
		_, _ = svc.Rediscover(context.Background(), admin, "srv1")
		_ = svc.DeleteServer(admin, "srv1")
		_, _ = svc.ListServerTools(admin, "srv1")
	}
}
