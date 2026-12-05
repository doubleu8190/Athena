package service

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"
	"unsafe"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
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

type mcpExtraRT func(*http.Request) (*http.Response, error)

func (f mcpExtraRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func injectMcpTransportHTTP(tc *mcpclient.McpTransportClient, rt http.RoundTripper) {
	v := reflect.ValueOf(tc).Elem().FieldByName("httpClient")
	ptr := (**http.Client)(unsafe.Pointer(v.UnsafeAddr()))
	*ptr = &http.Client{Transport: rt}
}

func makeMockMcpHTTPTransport(tools []map[string]any) *mcpclient.McpTransportClient {
	tc := mcpclient.NewMcpTransportClient(config.MCPProperties{})
	injectMcpTransportHTTP(tc, mcpExtraRT(func(r *http.Request) (*http.Response, error) {
		raw, _ := io.ReadAll(r.Body)
		var req map[string]any
		_ = json.Unmarshal(raw, &req)
		method, _ := req["method"].(string)
		h := make(http.Header)
		h.Set("Content-Type", "application/json")
		h.Set("Mcp-Session-Id", "sid-extra")
		switch method {
		case "initialize":
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"jsonrpc":"2.0","id":1,"result":{"capabilities":{"tools":{}}}}`))}, nil
		case "notifications/initialized":
			return &http.Response{StatusCode: 202, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
		case "tools/list":
			b, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 2, "result": map[string]any{"tools": tools}})
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(bytes.NewReader(b))}, nil
		}
		return &http.Response{StatusCode: 500, Header: h, Body: io.NopCloser(strings.NewReader(""))}, nil
	}))
	return tc
}

func TestMcpServiceUpdateHTTPAndVisibility(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.NewSecretCipher(bytes.Repeat([]byte{0x44}, 32), 1)
	sealed, _ := cipher.Seal("s_http", common.SecretPurposeHTTPHeaders, map[string]string{"X-Api": "old"})
	cfgJSON := `{"url":"https://mcp.local/v1"}`
	srvTransport := "streamable_http"
	srvVis := "company"
	var srvOwnerDept driver.Value = nil
	srvVersion := int64(1)
	querySelectCount := 0
	bumpOnForUpdate := false

	msOnce.Do(func() { sql.Register("mcp_svc_mock_pg", &msDrv{}) })
	msMu.Lock()
	msHs[t.Name()] = &msHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &msRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &msRows{cols: []string{"id", "name", "status", "deleted_at"}, data: [][]driver.Value{{"dept1", "Eng", "active", nil}}}, nil
			case strings.Contains(ql, `from "resource_visibility_grants"`):
				return &msRows{cols: []string{"id", "resource_type", "resource_id", "target_type", "target_id", "include_subdepartments", "created_at"}}, nil
			case strings.Contains(ql, `from "mcp_servers"`):
				querySelectCount++
				ver := srvVersion
				if bumpOnForUpdate && strings.Contains(ql, "for update") {
					ver = srvVersion + 1
				}
				return &msRows{
					cols: []string{"id", "name", "transport", "config_json", "secrets_ciphertext", "secrets_nonce", "key_version", "config_version", "enabled", "visibility_scope", "owner_department_id", "created_at", "updated_at"},
					data: [][]driver.Value{{"s_http", "HttpSrv", srvTransport, cfgJSON, sealed.Ciphertext, sealed.Nonce, int64(1), ver, true, srvVis, srvOwnerDept, now, now}},
				}, nil
			case strings.Contains(ql, `from "mcp_tools"`):
				return &msRows{
					cols: []string{"id", "server_id", "remote_name", "model_name", "description", "input_schema_json", "created_at"},
					data: [][]driver.Value{
						{"t1", "s_http", "keep_tool", "mcp_s_http_keep", "Old", `{"type":"object"}`, now},
						{"t2", "s_http", "drop_tool", "mcp_s_http_drop", "Drop", `{"type":"object"}`, now},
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
	tc := makeMockMcpHTTPTransport([]map[string]any{
		{"name": "keep_tool", "description": "Updated", "inputSchema": map[string]any{"type": "object"}},
		{"name": "brand_new", "description": "New", "inputSchema": map[string]any{"type": "object"}},
	})
	svc := NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, tc, cipher)
	actor := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}

	// RegisterMcp streamable_http with department visibility + grants
	u := "https://mcp.local/v1"
	deptID := "dept1"
	regResp, err := svc.RegisterMcp(context.Background(), actor, &mcpmodel.McpServerCreateRequest{
		Name:              "HttpSrv",
		Transport:         "streamable_http",
		URL:               &u,
		Headers:           map[string]string{"X-Api": "v1"},
		VisibilityScope:   "department",
		OwnerDepartmentID: &deptID,
		VisibilityGrants:  []mcpmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "dept1", IncludeSubdepartments: true}},
	})
	if err != nil || regResp.ToolCount != 2 {
		t.Fatalf("RegisterMcp http+dept failed: %+v %v", regResp, err)
	}

	// RegisterMcp with invalid visibility scope / nil secretCipher
	if _, err := svc.RegisterMcp(context.Background(), actor, &mcpmodel.McpServerCreateRequest{
		Name: "X", Transport: "streamable_http", URL: &u, VisibilityScope: "invalid_scope",
	}); err == nil {
		t.Fatalf("expected visibility_scope_invalid")
	}
	svcNoCipher := NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, tc, nil)
	if _, err := svcNoCipher.RegisterMcp(context.Background(), actor, &mcpmodel.McpServerCreateRequest{
		Name: "X", Transport: "streamable_http", URL: &u, Headers: map[string]string{"A": "B"},
	}); err == nil {
		t.Fatalf("expected mcp_secret_key_missing")
	}

	// UpdateServer: nil req, blank name, blank URL
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", nil); err == nil {
		t.Fatalf("expected error on nil update req")
	}
	blank := "   "
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{Name: &blank}); err == nil {
		t.Fatalf("expected error on blank name")
	}
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{URL: &blank}); err == nil {
		t.Fatalf("expected error on blank url")
	}
	badScope := "bad_scope"
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{VisibilityScope: &badScope}); err == nil {
		t.Fatalf("expected error on bad visibility scope")
	}

	// UpdateServer: streamable_http URL + Headers + department visibility + grants
	u2 := "https://mcp.local/v2"
	deptScope := "department"
	upd, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{
		URL:               &u2,
		Headers:           map[string]string{"X-Api": "v2"},
		VisibilityScope:   &deptScope,
		OwnerDepartmentID: &deptID,
		VisibilityGrants:  []mcpmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "dept1"}},
	})
	if err != nil || upd.ConfigVersion != 2 {
		t.Fatalf("UpdateServer http+headers+dept failed: %+v %v", upd, err)
	}

	// UpdateServer: streamable_http ClearSecrets + no URL change + back to company scope
	compScope := "company"
	upd2, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{
		ClearSecrets:    true,
		VisibilityScope: &compScope,
	})
	if err != nil || upd2.HasSecrets {
		t.Fatalf("UpdateServer clear secrets failed: %+v %v", upd2, err)
	}

	// UpdateServer: streamable_http with no cfgChanged (only name)
	newName := "HttpSrvRenamed"
	if upd3, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{Name: &newName}); err != nil || upd3.Name != newName {
		t.Fatalf("UpdateServer name only failed: %+v %v", upd3, err)
	}

	// Rediscover config version conflict
	bumpOnForUpdate = true
	if _, err := svc.Rediscover(context.Background(), actor, "s_http"); err == nil {
		t.Fatalf("expected mcp_config_version_conflict")
	}
	bumpOnForUpdate = false

	// Rediscover happy path on streamable_http
	if rd, err := svc.Rediscover(context.Background(), actor, "s_http"); err != nil || rd.ToolCount != 2 {
		t.Fatalf("Rediscover http failed: %+v %v", rd, err)
	}

	// ResolveRuntimeConfig edge cases
	kv := 1
	// 1) streamable_http with nil cipher
	if _, _, err := svcNoCipher.ResolveRuntimeConfig(&mcpentity.McpServerEntity{
		ID: "s_http", Transport: "streamable_http", ConfigJSON: typehandler.JSONMap{"url": "https://a"},
		SecretsCiphertext: []byte("enc"), SecretsNonce: []byte("non"), KeyVersion: &kv,
	}); err == nil {
		t.Fatalf("expected mcp_secret_key_missing")
	}
	// 2) decrypt failure (bad ciphertext)
	if _, _, err := svc.ResolveRuntimeConfig(&mcpentity.McpServerEntity{
		ID: "s_http", Transport: "streamable_http", ConfigJSON: typehandler.JSONMap{"url": "https://a"},
		SecretsCiphertext: []byte("corrupt"), SecretsNonce: []byte("bad"),
	}); err == nil {
		t.Fatalf("expected mcp_secret_decrypt_failed")
	}
	// 3) stdio with args slice
	cfgOut, secOut, err := svc.ResolveRuntimeConfig(&mcpentity.McpServerEntity{
		ID: "s_stdio", Transport: "stdio",
		ConfigJSON: typehandler.JSONMap{"command": "/bin/echo", "args": []any{"-n", "hi"}, "cwd": "/tmp"},
	})
	if err != nil || len(secOut) != 0 {
		t.Fatalf("ResolveRuntimeConfig stdio failed: %v", err)
	}
	if sc, ok := cfgOut.(mcpmodel.StdioConfig); !ok || len(sc.Args) != 2 || sc.Cwd != "/tmp" {
		t.Fatalf("unexpected StdioConfig: %+v", cfgOut)
	}

	// UpdateServer stdio validation: blank command, env update
	srvTransport = "stdio"
	cfgJSON = `{"command":"/bin/echo","args":["-n"],"cwd":"/tmp"}`
	sealed, _ = cipher.Seal("s_http", common.SecretPurposeStdioEnvironment, map[string]string{"E": "1"})
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{Command: &blank}); err == nil {
		t.Fatalf("expected mcp_stdio_command_invalid")
	}
	// Discover failure when transport errors
	injectMcpTransportHTTP(tc, mcpExtraRT(func(r *http.Request) (*http.Response, error) {
		return nil, errors.New("net down")
	}))
	srvTransport = "streamable_http"
	cfgJSON = `{"url":"https://mcp.local/v1"}`
	sealed, _ = cipher.Seal("s_http", common.SecretPurposeHTTPHeaders, map[string]string{"X-Api": "old"})
	if _, err := svc.UpdateServer(context.Background(), actor, "s_http", &mcpmodel.McpServerUpdateRequest{Headers: map[string]string{"X": "Y"}}); err == nil {
		t.Fatalf("expected discover error")
	}
	if _, err := svc.Rediscover(context.Background(), actor, "s_http"); err == nil {
		t.Fatalf("expected rediscover transport error")
	}
}
