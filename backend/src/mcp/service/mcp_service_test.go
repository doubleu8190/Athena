package service

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	mcpclient "athena-golang/src/mcp/client"
	mcpentity "athena-golang/src/mcp/entity"
	mcprepository "athena-golang/src/mcp/repository"
	mcpmodel "athena-golang/src/mcp/model"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type msRes struct{ n int64 }

func (r msRes) LastInsertId() (int64, error) { return 0, nil }
func (r msRes) RowsAffected() (int64, error) { return r.n, nil }

type msRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *msRows) Columns() []string { return r.cols }
func (r *msRows) Close() error      { return nil }
func (r *msRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type msHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	msOnce sync.Once
	msMu   sync.Mutex
	msHs   = map[string]*msHandler{}
)

type msDrv struct{}

func (d *msDrv) Open(dsn string) (driver.Conn, error) {
	msMu.Lock()
	h := msHs[dsn]
	msMu.Unlock()
	return &msConn{h: h}, nil
}

type msConn struct{ h *msHandler }

func (c *msConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *msConn) Close() error                        { return nil }
func (c *msConn) Begin() (driver.Tx, error)           { return &msTx{}, nil }
func (c *msConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &msTx{}, nil
}
func (c *msConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return msRes{n: 1}, nil
}
func (c *msConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &msRows{}, nil
}

type msTx struct{}

func (t *msTx) Commit() error   { return nil }
func (t *msTx) Rollback() error { return nil }

func TestMcpServiceFull(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	dir := t.TempDir()
	script := filepath.Join(dir, "mcp_srv.sh")
	sh := `#!/bin/sh
while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*)
      echo '{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}'
      ;;
    *'"method":"tools/list"'*)
      echo '{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"echo","description":"Echo","inputSchema":{"type":"object"}},{"name":"new_tool","description":"New","inputSchema":{"type":"object"}}]}}'
      ;;
  esac
done
`
	if err := os.WriteFile(script, []byte(sh), 0o700); err != nil {
		t.Fatalf("write script: %v", err)
	}

	cipher, _ := crypto.NewSecretCipher(bytes.Repeat([]byte{0x33}, 32), 1)
	sealed, _ := cipher.Seal("s1", common.SecretPurposeStdioEnvironment, map[string]string{"TOKEN": "v1"})
	cfgJSON := `{"command":"` + script + `","args":[],"cwd":"` + dir + `"}`
	srvFound := true

	msOnce.Do(func() { sql.Register("mcp_svc_mock_pg", &msDrv{}) })
	msMu.Lock()
	msHs[t.Name()] = &msHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &msRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				if !srvFound {
					return &msRows{cols: []string{"id"}}, nil
				}
				return &msRows{
					cols: []string{"id", "name", "transport", "config_json", "secrets_ciphertext", "secrets_nonce", "key_version", "config_version", "enabled", "visibility_scope", "created_at", "updated_at"},
					data: [][]driver.Value{{"s1", "StdioSrv", "stdio", cfgJSON, sealed.Ciphertext, sealed.Nonce, int64(1), int64(1), true, "company", now, now}},
				}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &msRows{
					cols: []string{"id", "server_id", "remote_name", "model_name", "description", "input_schema_json", "created_at"},
					data: [][]driver.Value{
						{"t1", "s1", "echo", "mcp_s1_echo", "Old", `{"type":"object"}`, now},
						{"t2", "s1", "stale_tool", "mcp_s1_stale", "Stale", `{"type":"object"}`, now},
					},
				}, nil
			default:
				return &msRows{}, nil
			}
		},
	}
	msMu.Unlock()
	t.Cleanup(func() { msMu.Lock(); delete(msHs, t.Name()); msMu.Unlock() })

	sqlDB, _ := sql.Open("mcp_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})

	accSvc := accservice.NewAccessPolicyService(
		db,
		orgrepository.NewUserRepository(db),
		orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db),
		orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	svc := NewMcpService(
		db,
		mcprepository.NewMcpServerRepository(db),
		mcprepository.NewMcpToolRepository(db),
		accSvc,
		mcpclient.NewMcpTransportClient(config.MCPProperties{}),
		cipher,
	)

	actor := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	// Non-admin forbidden
	if _, err := svc.ListServers(nil, nil); err == nil {
		t.Fatalf("expected forbidden")
	}

	// RegisterMcp validation & success
	if _, err := svc.RegisterMcp(context.Background(), actor, nil); err == nil {
		t.Fatalf("expected invalid on nil req")
	}
	if _, err := svc.RegisterMcp(context.Background(), actor, &mcpmodel.McpServerCreateRequest{Name: "S", Transport: "bad"}); err == nil {
		t.Fatalf("expected unsupported transport")
	}
	en := true
	created, err := svc.RegisterMcp(context.Background(), actor, &mcpmodel.McpServerCreateRequest{
		Name:      "StdioSrv",
		Transport: "stdio",
		Command:   &script,
		Args:      []string{},
		Cwd:       &dir,
		Env:       map[string]string{"K": "V"},
		Enabled:   &en,
	})
	if err != nil || created.ToolCount != 2 || !created.HasSecrets {
		t.Fatalf("RegisterMcp failed: %+v %v", created, err)
	}

	// ListServers, GetServer, ListServerTools
	if list, err := svc.ListServers(actor, &en); err != nil || len(list.Items) != 1 {
		t.Fatalf("ListServers failed: %+v %v", list, err)
	}
	if got, err := svc.GetServer(actor, "s1"); err != nil || got.ID != "s1" {
		t.Fatalf("GetServer failed: %+v %v", got, err)
	}
	if tools, err := svc.ListServerTools(actor, "s1"); err != nil || len(tools) != 2 {
		t.Fatalf("ListServerTools failed: %+v %v", tools, err)
	}

	// UpdateServer (stdio with cfgChanged=true)
	newName := "StdioSrv2"
	if upd, err := svc.UpdateServer(context.Background(), actor, "s1", &mcpmodel.McpServerUpdateRequest{
		Name:         &newName,
		Command:      &script,
		Args:         []string{},
		Cwd:          &dir,
		ClearSecrets: true,
	}); err != nil || upd.Name != "StdioSrv2" {
		t.Fatalf("UpdateServer failed: %+v %v", upd, err)
	}

	// SetEnabled
	fa := false
	if _, err := svc.SetEnabled(actor, "s1", nil); err == nil {
		t.Fatalf("expected error on nil enabled")
	}
	if res, err := svc.SetEnabled(actor, "s1", &fa); err != nil || res.Enabled {
		t.Fatalf("SetEnabled failed: %+v %v", res, err)
	}

	// Rediscover
	if res, err := svc.Rediscover(context.Background(), actor, "s1"); err != nil || res.ToolCount != 2 {
		t.Fatalf("Rediscover failed: %+v %v", res, err)
	}

	// DeleteServer
	if err := svc.DeleteServer(actor, "s1"); err != nil {
		t.Fatalf("DeleteServer failed: %v", err)
	}

	// Helpers
	if buildModelName("mcpsrv_1234567890", "!!!") != "mcp_34567890_tool" {
		t.Fatalf("buildModelName fallback unexpected: %s", buildModelName("mcpsrv_1234567890", "!!!"))
	}
	if len(buildModelName("mcpsrv_1234567890", strings.Repeat("a", 80))) != 64 {
		t.Fatalf("buildModelName truncation unexpected")
	}
	if _, _, err := toGrantInputs([]mcpmodel.VisibilityGrantDTO{{TargetType: "bad"}}); err == nil {
		t.Fatalf("expected invalid grant type")
	}
	if _, _, err := svc.ResolveRuntimeConfig(&mcpentity.McpServerEntity{Transport: "unknown"}); err == nil {
		t.Fatalf("expected unsupported transport")
	}
	u := "https://mcp.local/rpc"
	if _, _, _, _, err := parseTransportAndSecrets("streamable_http", &u, nil, nil, nil, nil, nil); err != nil {
		t.Fatalf("parseTransportAndSecrets http failed: %v", err)
	}
	if _, _, _, _, err := parseTransportAndSecrets("streamable_http", nil, nil, nil, nil, nil, nil); err == nil {
		t.Fatalf("expected http url invalid")
	}
	if _, _, _, _, err := parseTransportAndSecrets("stdio", nil, nil, nil, nil, nil, nil); err == nil {
		t.Fatalf("expected stdio cmd invalid")
	}

	// Not found branches
	srvFound = false
	if _, err := svc.GetServer(actor, "s1"); err == nil {
		t.Fatalf("expected not found")
	}
}
