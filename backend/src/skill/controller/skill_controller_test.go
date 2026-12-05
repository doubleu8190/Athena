package controller

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	skillrepository "athena-golang/src/skill/repository"
	skillservice "athena-golang/src/skill/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type skcRes struct{ n int64 }

func (r skcRes) LastInsertId() (int64, error) { return 0, nil }
func (r skcRes) RowsAffected() (int64, error) { return r.n, nil }

type skcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *skcRows) Columns() []string { return r.cols }
func (r *skcRows) Close() error      { return nil }
func (r *skcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type skcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	skcOnce sync.Once
	skcMu   sync.Mutex
	skcHs   = map[string]*skcH{}
)

type skcDrv struct{}

func (d *skcDrv) Open(dsn string) (driver.Conn, error) {
	skcMu.Lock()
	h := skcHs[dsn]
	skcMu.Unlock()
	return &skcConn{h: h}, nil
}

type skcConn struct{ h *skcH }

func (c *skcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *skcConn) Close() error                        { return nil }
func (c *skcConn) Begin() (driver.Tx, error)           { return &skcTx{}, nil }
func (c *skcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &skcTx{}, nil
}
func (c *skcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return skcRes{n: 1}, nil
}
func (c *skcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &skcRows{}, nil
}

type skcTx struct{}

func (t *skcTx) Commit() error   { return nil }
func (t *skcTx) Rollback() error { return nil }

func makeMultipart(t *testing.T, field, filename string, content []byte, extra map[string]string) (*bytes.Buffer, string) {
	t.Helper()
	var buf bytes.Buffer
	w := multipart.NewWriter(&buf)
	fw, err := w.CreateFormFile(field, filename)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = fw.Write(content)
	for k, v := range extra {
		_ = w.WriteField(k, v)
	}
	_ = w.Close()
	return &buf, w.FormDataContentType()
}

func TestSkillController(t *testing.T) {
	gin.SetMode(gin.TestMode)
	now := time.Now().UTC().Truncate(time.Second)
	skillScope := "department"
	skillFormat := "package"

	skcOnce.Do(func() { sql.Register("skill_ctl_mock_pg", &skcDrv{}) })
	skcMu.Lock()
	skcHs[t.Name()] = &skcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "coalesce(max(ordinal)"):
				return &skcRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "count(*)"):
				if strings.Contains(ql, `"skills"`) {
					return &skcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
				}
				return &skcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &skcRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &skcRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &skcRows{
					cols: []string{"id", "slug", "scope", "owner_id", "owner_department_id", "current_version_id", "enabled", "format", "revision", "created_at", "updated_at"},
					data: [][]driver.Value{{"sk1", "demo-skill", skillScope, "admin1", "d1", "v1", true, skillFormat, int64(1), now, now}},
				}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				if strings.Contains(ql, "idempotency_key") {
					return &skcRows{cols: []string{"id"}}, nil
				}
				return &skcRows{
					cols: []string{"id", "skill_id", "ordinal", "label", "guide", "manifest", "created_at"},
					data: [][]driver.Value{{"v1", "sk1", int64(1), "v1", "Guide", `{"slug":"demo-skill","name":"Demo","description":"Desc"}`, now}},
				}, nil
			case strings.Contains(ql, `from "skill_executions"`):
				return &skcRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_record_id", "skill_id", "skill_version_id", "script_path", "parameters_sha256", "status", "log_object_key", "created_at"},
					data: [][]driver.Value{{"e1", "r1", "s1", "tc1", "sk1", "v1", "scripts/run.py", "h", "succeeded", "skill-logs/e1.log", now}},
				}, nil
			default:
				return &skcRows{}, nil
			}
		},
	}
	skcMu.Unlock()
	t.Cleanup(func() { skcMu.Lock(); delete(skcHs, t.Name()); skcMu.Unlock() })

	sqlDB, _ := sql.Open("skill_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	_ = store.PutBytes(context.Background(), "skill-logs/e1.log", []byte("hello log"), "text/plain")
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	sm := skillrepository.NewSkillRepository(db)
	vm := skillrepository.NewSkillVersionRepository(db)
	em := skillrepository.NewSkillExecutionRepository(db)
	ctl := NewSkillController(skillservice.NewSkillService(db, sm, vm, em, accSvc, store), skillservice.NewPersonalSkillService(db, sm, vm))

	withAuth := true
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	doReq := func(method, path, body, ct, idem string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if ct != "" {
			req.Header.Set("Content-Type", ct)
		}
		if idem != "" {
			req.Header.Set("Idempotency-Key", idem)
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		return w
	}

	// Unauthenticated check
	withAuth = false
	if w := doReq(http.MethodGet, "/api/v1/skills", "", "", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", w.Code)
	}
	withAuth = true

	// Build zip bytes
	var zbuf bytes.Buffer
	zw := zip.NewWriter(&zbuf)
	fw, _ := zw.Create("SKILL.md")
	_, _ = fw.Write([]byte("---\nslug: demo-skill\nname: Demo\ndescription: Desc\n---\nGuide"))
	_ = zw.Close()

	// Admin endpoints
	if w := doReq(http.MethodGet, "/api/v1/skills", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("ListSkills: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skills", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("ListAdminSkills: %d", w.Code)
	}
	mpBuf, mpCT := makeMultipart(t, "package", "demo.zip", zbuf.Bytes(), map[string]string{"label": "v1", "scope": "company"})
	req := httptest.NewRequest(http.MethodPost, "/api/v1/admin/skills/import", mpBuf)
	req.Header.Set("Content-Type", mpCT)
	req.Header.Set("Idempotency-Key", "k-imp-1")
	w := httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusCreated {
		t.Fatalf("ImportSkillPackage: %d %s", w.Code, w.Body.String())
	}

	mdBuf, mdCT := makeMultipart(t, "file", "demo.md", []byte("# Hello"), nil)
	req = httptest.NewRequest(http.MethodPost, "/api/v1/admin/skills/parse-markdown", mdBuf)
	req.Header.Set("Content-Type", mdCT)
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusOK {
		t.Fatalf("ParseAdminMarkdown: %d %s", w.Code, w.Body.String())
	}

	if w := doReq(http.MethodPost, "/api/v1/admin/skills/markdown", `{"slug":"md1","name":"MD","description":"D","guide":"G","scope":"company"}`, "application/json", "k-md-1"); w.Code != http.StatusCreated {
		t.Fatalf("CreateAdminMarkdown: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skills/sk1", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("GetAdminSkill: %d", w.Code)
	}

	pvBuf, pvCT := makeMultipart(t, "package", "demo.zip", zbuf.Bytes(), map[string]string{"label": "v2", "activate": "true", "expected_revision": "1"})
	req = httptest.NewRequest(http.MethodPost, "/api/v1/admin/skills/sk1/versions", pvBuf)
	req.Header.Set("Content-Type", pvCT)
	req.Header.Set("Idempotency-Key", "k-pv-1")
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusCreated {
		t.Fatalf("PublishAdminPackageVersion: %d %s", w.Code, w.Body.String())
	}

	skillFormat = "markdown"
	if w := doReq(http.MethodPost, "/api/v1/admin/skills/sk1/versions/markdown", `{"name":"N","description":"D","guide":"G","expected_revision":1}`, "application/json", "k-mv-1"); w.Code != http.StatusCreated {
		t.Fatalf("PublishAdminMarkdownVersion: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skills/sk1/versions?page=1&page_size=10", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("ListAdminVersions: %d", w.Code)
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skills/sk1/versions/v1", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("GetAdminVersion: %d", w.Code)
	}
	if w := doReq(http.MethodPatch, "/api/v1/admin/skills/sk1", `{"enabled":true,"expected_revision":1}`, "application/json", ""); w.Code != http.StatusOK {
		t.Fatalf("ConfigureAdminSkill: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skill-executions/tc1", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("GetExecution: %d", w.Code)
	}
	if w := doReq(http.MethodGet, "/api/v1/admin/skill-executions/tc1/log", "", "", ""); w.Code != http.StatusOK || w.Body.String() != "hello log" {
		t.Fatalf("GetExecutionLog: %d %q", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodDelete, "/api/v1/admin/skills/sk1?expected_revision=1", "", "", ""); w.Code != http.StatusNoContent {
		t.Fatalf("DeleteAdminSkill: %d %s", w.Code, w.Body.String())
	}

	// Personal endpoints
	skillScope = "personal"
	if w := doReq(http.MethodGet, "/api/v1/me/skills", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("ListPersonalSkills: %d", w.Code)
	}
	pmdBuf, pmdCT := makeMultipart(t, "file", "p.md", []byte("# P"), nil)
	req = httptest.NewRequest(http.MethodPost, "/api/v1/me/skills/parse", pmdBuf)
	req.Header.Set("Content-Type", pmdCT)
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusOK {
		t.Fatalf("ParsePersonalMarkdown: %d", w.Code)
	}
	if w := doReq(http.MethodPost, "/api/v1/me/skills", `{"slug":"ps1","name":"P","description":"D","guide":"G"}`, "application/json", "k-ps-1"); w.Code != http.StatusCreated {
		t.Fatalf("CreatePersonalSkill: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodGet, "/api/v1/me/skills/sk1", "", "", ""); w.Code != http.StatusOK {
		t.Fatalf("GetPersonalSkill: %d", w.Code)
	}
	if w := doReq(http.MethodPost, "/api/v1/me/skills/sk1/versions", `{"name":"P2","description":"D2","guide":"G2","expected_revision":1}`, "application/json", "k-pv-2"); w.Code != http.StatusCreated {
		t.Fatalf("PublishPersonalVersion: %d %s", w.Code, w.Body.String())
	}
	if w := doReq(http.MethodPatch, "/api/v1/me/skills/sk1", `{"enabled":false,"expected_revision":1}`, "application/json", ""); w.Code != http.StatusOK {
		t.Fatalf("TogglePersonalSkill: %d", w.Code)
	}
	if w := doReq(http.MethodDelete, "/api/v1/me/skills/sk1?expected_revision=1", "", "", ""); w.Code != http.StatusNoContent {
		t.Fatalf("DeletePersonalSkill: %d", w.Code)
	}
}
