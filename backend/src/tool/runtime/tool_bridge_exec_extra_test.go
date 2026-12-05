package runtime

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	fileservice "athena-golang/src/file/service"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	mcpclient "athena-golang/src/mcp/client"
	mcpentity "athena-golang/src/mcp/entity"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	orgrepository "athena-golang/src/org/repository"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	"athena-golang/src/sandbox"
	"athena-golang/src/security/crypto"
	sessrepository "athena-golang/src/session/repository"
	skillrepository "athena-golang/src/skill/repository"
	skillrt "athena-golang/src/skill/runtime"
	skillservice "athena-golang/src/skill/service"
	"athena-golang/src/storage"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type trMemRT struct {
	mu      sync.Mutex
	objects map[string][]byte
}

func (m *trMemRT) RoundTrip(req *http.Request) (*http.Response, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	trimmed := strings.TrimPrefix(req.URL.Path, "/")
	_, key, hasKey := strings.Cut(trimmed, "/")
	hdr := make(http.Header)
	hdr.Set("ETag", `"deadbeef"`)
	hdr.Set("Last-Modified", "Mon, 01 Jan 2026 00:00:00 GMT")
	switch req.Method {
	case http.MethodHead:
		if !hasKey || key == "" {
			return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
		}
		data, ok := m.objects[key]
		if !ok {
			return &http.Response{StatusCode: 404, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
		}
		hdr.Set("Content-Length", strconv.Itoa(len(data)))
		return &http.Response{StatusCode: 200, Header: hdr, ContentLength: int64(len(data)), Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodPut:
		body, _ := io.ReadAll(req.Body)
		if req.Header.Get("X-Amz-Content-Sha256") == "STREAMING-AWS4-HMAC-SHA256-PAYLOAD" {
			var out []byte
			for len(body) > 0 {
				idx := bytes.Index(body, []byte("\r\n"))
				if idx < 0 {
					break
				}
				n, err := strconv.ParseInt(strings.TrimSpace(strings.Split(string(body[:idx]), ";")[0]), 16, 64)
				body = body[idx+2:]
				if err != nil || n == 0 || int(n) > len(body) {
					break
				}
				out = append(out, body[:n]...)
				body = body[n:]
				if bytes.HasPrefix(body, []byte("\r\n")) {
					body = body[2:]
				}
			}
			body = out
		}
		m.objects[key] = body
		return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodGet:
		data, ok := m.objects[key]
		if !ok {
			return &http.Response{StatusCode: 404, Header: hdr, Body: io.NopCloser(strings.NewReader(`<Error><Code>NoSuchKey</Code></Error>`))}, nil
		}
		out := data
		status := 200
		if rng := req.Header.Get("Range"); strings.HasPrefix(rng, "bytes=") {
			parts := strings.Split(strings.TrimPrefix(rng, "bytes="), "-")
			if len(parts) == 2 {
				s, _ := strconv.Atoi(parts[0])
				e, _ := strconv.Atoi(parts[1])
				if s >= 0 && s < len(data) {
					if e >= len(data) {
						e = len(data) - 1
					}
					out = data[s : e+1]
					status = 206
					hdr.Set("Content-Range", "bytes "+strconv.Itoa(s)+"-"+strconv.Itoa(e)+"/"+strconv.Itoa(len(data)))
				}
			}
		}
		hdr.Set("Content-Length", strconv.Itoa(len(out)))
		return &http.Response{StatusCode: status, Header: hdr, ContentLength: int64(len(out)), Body: io.NopCloser(bytes.NewReader(out))}, nil
	default:
		return &http.Response{StatusCode: 204, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
}

func newTRMemStorage(t *testing.T) *storage.ObjectStorageService {
	t.Helper()
	mc, _ := minio.New("mock.local:9000", &minio.Options{
		Creds: credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""), Secure: false,
		Region: "us-east-1", BucketLookup: minio.BucketLookupPath, Transport: &trMemRT{objects: map[string][]byte{}},
	})
	svc := storage.NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	v := reflect.ValueOf(svc).Elem()
	fc := v.FieldByName("client")
	reflect.NewAt(fc.Type(), unsafe.Pointer(fc.UnsafeAddr())).Elem().Set(reflect.ValueOf(mc))
	fb := v.FieldByName("verifiedBucket")
	reflect.NewAt(fb.Type(), unsafe.Pointer(fb.UnsafeAddr())).Elem().SetString("test-bucket")
	return svc
}

type trxH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	trxOnce sync.Once
	trxMu   sync.Mutex
	trxHs   = map[string]*trxH{}
)

type trxDrv struct{}

func (d *trxDrv) Open(dsn string) (driver.Conn, error) {
	trxMu.Lock()
	h := trxHs[dsn]
	trxMu.Unlock()
	return &trxConn{h: h}, nil
}

type trxConn struct{ h *trxH }

func (c *trxConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *trxConn) Close() error                        { return nil }
func (c *trxConn) Begin() (driver.Tx, error)           { return &trTx{}, nil }
func (c *trxConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &trTx{}, nil
}
func (c *trxConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return trRes{n: 1}, nil
}
func (c *trxConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &trRows{}, nil
}

func TestToolBridgeAllBuiltinsAndMCP(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	store := newTRMemStorage(t)
	_ = store.PutBytes(context.Background(), "session-files/s1/f1.txt", []byte("file content"), "text/plain")
	var zbuf bytes.Buffer
	zw := zip.NewWriter(&zbuf)
	fw, _ := zw.Create("templates/ref.txt")
	_, _ = fw.Write([]byte("template ref"))
	fw2, _ := zw.Create("scripts/run.py")
	_, _ = fw2.Write([]byte("print('hi')"))
	_ = zw.Close()
	_ = store.PutBytes(context.Background(), "skills/s1.zip", zbuf.Bytes(), "application/zip")

	trxOnce.Do(func() { sql.Register("tool_rt_exec_mock_pg", &trxDrv{}) })
	trxMu.Lock()
	trxHs[t.Name()] = &trxH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "users"`):
				return &trRows{cols: []string{"id", "role", "status", "employee_no"}, data: [][]driver.Value{{"u1", "super_admin", "active", "E01"}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &trRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			case strings.Contains(ql, "session_files"):
				return &trRows{cols: []string{"id", "session_id", "owner_id", "kind", "filename", "media_type", "size_bytes", "object_key", "extracted_text_key", "extracted_text_bytes", "status", "created_at", "updated_at"}, data: [][]driver.Value{{"f1", "s1", "u1", "upload", "f1.txt", "text/plain", int64(12), "session-files/s1/f1.txt", "session-files/s1/f1.txt", int64(12), "ready", now, now}}}, nil
			case strings.Contains(ql, "knowledge_bases"):
				return &trRows{cols: []string{"id", "owner_id", "name", "visibility_scope", "created_at", "updated_at"}, data: [][]driver.Value{{"kb1", "u1", "KB", "personal", now, now}}}, nil
			case strings.Contains(ql, "knowledge_chunks"):
				return &trRows{cols: []string{"id", "knowledge_base_id", "document_id", "document_title", "version_id", "chunk_index", "content", "locator", "score"}, data: [][]driver.Value{{"c1", "kb1", "d1", "Doc", "v1", int64(1), "kb hit", `{"chunk_index":1}`, float64(0.9)}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &trRows{cols: []string{"id", "slug", "scope", "current_version_id", "enabled", "script_requires_approval", "format", "created_at", "updated_at"}, data: [][]driver.Value{{"sk1", "demo", "company", "v1", true, true, "package", now, now}}}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				return &trRows{cols: []string{"id", "skill_id", "ordinal", "guide", "manifest", "object_key", "created_at"}, data: [][]driver.Value{{"v1", "sk1", int64(1), "Guide", `{"scripts":[{"path":"scripts/run.py"}],"resources":["templates/ref.txt"]}`, "skills/s1.zip", now}}}, nil
			default:
				return &trRows{}, nil
			}
		},
	}
	trxMu.Unlock()
	t.Cleanup(func() { trxMu.Lock(); delete(trxHs, t.Name()); trxMu.Unlock() })

	sqlDB, _ := sql.Open("tool_rt_exec_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	props := &config.AthenaProperties{
		Sandbox: config.SandboxProperties{Mode: "local", ToolEnabled: true, ToolRequiresApproval: true, TimeoutSeconds: 5, MaxTimeoutSeconds: 10},
	}
	um := orgrepository.NewUserRepository(db)
	accSvc := accservice.NewAccessPolicyService(db, um, orgrepository.NewDepartmentRepository(db), orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db), accrepository.NewResourceVisibilityGrantRepository(db))
	fileSvc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), store)
	prefSvc := prefservice.NewPreferenceService(db, prefrepository.NewUserWorkProfileRepository(db), prefrepository.NewUserMemoryRepository(db), um)
	kbSvc := kbservice.NewKnowledgeSearchService(kbrepository.NewKnowledgeBaseRepository(db), kbrepository.NewKnowledgeChunkRepository(db), accSvc, nil, nil, kbpipe.NewChineseTokenizer(), 0.35, config.RerankProperties{})
	skillSvc := skillservice.NewSkillService(db, skillrepository.NewSkillRepository(db), skillrepository.NewSkillVersionRepository(db), skillrepository.NewSkillExecutionRepository(db), accSvc, store)
	skillExec := skillrt.NewSkillScriptExecutor(skillrepository.NewSkillExecutionRepository(db), store, func(context.Context, string, string, []byte, string, map[string]any, string, string, string, []string) (string, string, int, []map[string]any, error) {
		return "script out", "", 0, nil, nil
	})
	sbExec := sandbox.NewSandboxToolExecutor(fakeIsolatedSandbox{}, sandbox.NewSandboxWorkspaceService(fileSvc, props), props)
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	mcpTransport := mcpclient.NewMcpTransportClient(config.MCPProperties{})
	mcpSvc := mcpservice.NewMcpService(db, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db), accSvc, mcpTransport, cipher)

	bridge := NewAthenaToolExecutionBridge(
		props, um, mcprepository.NewMcpServerRepository(db), mcprepository.NewMcpToolRepository(db),
		accSvc, mcpSvc, mcpTransport, kbSvc, fileSvc, prefSvc, skillSvc, skillExec, sbExec, store,
	)

	// ResolveToolCallRequiresApproval for skill_execute -> true from DB
	if !bridge.ResolveToolCallRequiresApproval("u1", &ToolDescriptor{ToolID: SkillExecuteToolID}, map[string]any{"slug": "demo"}) {
		t.Fatal("expected skill_execute to require approval")
	}
	// ListAvailableToolsForUser includes sandbox_execute
	if list, err := bridge.ListAvailableToolsForUser("u1", nil); err != nil || len(list) < 10 {
		t.Fatalf("expected >= 10 tools including sandbox_execute, got %d %v", len(list), err)
	}

	// KnowledgeSearchToolID
	if out, err := bridge.ExecuteToolWithKnowledgeBases(context.Background(), &ToolDescriptor{ToolID: KnowledgeSearchToolID}, "r1", "s1", "u1", "c1", map[string]any{"query": "kb", "top_k": float64(3)}, []string{"kb1"}); err != nil || !strings.Contains(out, "kb hit") {
		t.Fatalf("KnowledgeSearch failed: %q %v", out, err)
	}
	// SessionFileReadToolID
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SessionFileReadToolID}, "r1", "s1", "u1", "c1", map[string]any{"file_id": "f1", "offset": float64(0), "limit_bytes": float64(100)}); err != nil || !strings.Contains(out, "file content") {
		t.Fatalf("SessionFileRead failed: %q %v", out, err)
	}
	// SkillLoadToolID (hit + miss)
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillLoadToolID}, "r1", "s1", "u1", "c1", map[string]any{"slug": "demo"}); err != nil || !strings.Contains(out, "Guide") {
		t.Fatalf("SkillLoad failed: %q %v", out, err)
	}
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillLoadToolID}, "r1", "s1", "u1", "c1", map[string]any{"slug": "missing"}); err == nil {
		t.Fatal("expected skill_not_found")
	}
	// SkillReadResourceTool
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillReadResourceTool}, "r1", "s1", "u1", "c1", map[string]any{"slug": "demo", "path": "templates/ref.txt"}); err != nil || !strings.Contains(out, "template ref") {
		t.Fatalf("SkillReadResource failed: %q %v", out, err)
	}
	// SkillExecuteToolID
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SkillExecuteToolID}, "r1", "s1", "u1", "c1", map[string]any{"slug": "demo", "script_path": "scripts/run.py", "input_file_ids": []any{"f1"}}); err != nil || !strings.Contains(out, "script out") {
		t.Fatalf("SkillExecute failed: %q %v", out, err)
	}
	// SandboxExecuteToolID
	if out, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{ToolID: SandboxExecuteToolID}, "r1", "s1", "u1", "c1", map[string]any{"runtime": "bash", "script": "echo hi"}); err != nil || !strings.Contains(out, "hi") {
		t.Fatalf("SandboxExecute failed: %q %v", out, err)
	}
	// MCP tool error path (invalid config)
	if _, err := bridge.ExecuteTool(context.Background(), &ToolDescriptor{
		Source:    "mcp",
		McpServer: &mcpentity.McpServerEntity{ID: "srv1", Transport: "streamable_http"},
		McpTool:   &mcpentity.McpToolEntity{ID: "t1", RemoteName: "echo"},
	}, "r1", "s1", "u1", "c1", map[string]any{}); err == nil {
		t.Fatal("expected mcp error")
	}
}

type fakeIsolatedSandbox struct{}

func (fakeIsolatedSandbox) IsIsolatedRuntimeAvailable() bool { return true }
func (fakeIsolatedSandbox) IsRemote() bool                   { return false }
func (fakeIsolatedSandbox) Execute(*sandbox.SandboxExecutionRequest) (*sandbox.SandboxExecutionResult, error) {
	return &sandbox.SandboxExecutionResult{ExitCode: 0, Stdout: "hi"}, nil
}
