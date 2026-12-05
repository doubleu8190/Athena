package service

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	skillrepository "athena-golang/src/skill/repository"
	skillmodel "athena-golang/src/skill/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type sksRes struct{ n int64 }

func (r sksRes) LastInsertId() (int64, error) { return 0, nil }
func (r sksRes) RowsAffected() (int64, error) { return r.n, nil }

type sksRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *sksRows) Columns() []string { return r.cols }
func (r *sksRows) Close() error      { return nil }
func (r *sksRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type sksH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	sksOnce sync.Once
	sksMu   sync.Mutex
	sksHs   = map[string]*sksH{}
)

type sksDrv struct{}

func (d *sksDrv) Open(dsn string) (driver.Conn, error) {
	sksMu.Lock()
	h := sksHs[dsn]
	sksMu.Unlock()
	return &sksConn{h: h}, nil
}

type sksConn struct{ h *sksH }

func (c *sksConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *sksConn) Close() error                        { return nil }
func (c *sksConn) Begin() (driver.Tx, error)           { return &sksTx{}, nil }
func (c *sksConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sksTx{}, nil
}
func (c *sksConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return sksRes{n: 1}, nil
}
func (c *sksConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &sksRows{}, nil
}

type sksTx struct{}

func (t *sksTx) Commit() error   { return nil }
func (t *sksTx) Rollback() error { return nil }

func makeTestSkillZip(t *testing.T, slug string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	w, _ := zw.Create("SKILL.md")
	_, _ = w.Write([]byte("---\nslug: " + slug + "\nname: Demo\ndescription: Desc\nscripts:\n  - path: scripts/run.py\n    label: Run\n    purpose: Test\n---\nGuide body"))
	w2, _ := zw.Create("scripts/run.py")
	_, _ = w2.Write([]byte("print('ok')"))
	_ = zw.Close()
	return buf.Bytes()
}

func TestSkillServiceAndPersonalSkillService(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	skillScope := "company"
	skillFormat := "package"
	skillOwner := "u1"
	skillDept := "d1"
	slugCount := int64(0)
	idempFound := false
	execLogKey := "skill-logs/e1.log"

	sksOnce.Do(func() { sql.Register("skill_svc_mock_pg", &sksDrv{}) })
	sksMu.Lock()
	sksHs[t.Name()] = &sksH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "coalesce(max(ordinal)"):
				return &sksRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "count(*)"):
				if strings.Contains(ql, `"skills"`) {
					return &sksRows{cols: []string{"count"}, data: [][]driver.Value{{slugCount}}}, nil
				}
				return &sksRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sksRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &sksRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &sksRows{
					cols: []string{"id", "slug", "scope", "owner_id", "owner_department_id", "current_version_id", "enabled", "format", "revision", "created_at", "updated_at"},
					data: [][]driver.Value{{"sk1", "demo-skill", skillScope, skillOwner, skillDept, "v1", true, skillFormat, int64(1), now, now}},
				}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				if strings.Contains(ql, "idempotency_key") && !idempFound {
					return &sksRows{cols: []string{"id"}}, nil
				}
				return &sksRows{
					cols: []string{"id", "skill_id", "ordinal", "label", "guide", "manifest", "dependency_requirements", "dependency_check", "created_at"},
					data: [][]driver.Value{{"v1", "sk1", int64(1), "v1", "Guide", `{"slug":"demo-skill","name":"Demo","description":"Desc","scripts":[{"path":"scripts/run.py"}]}`, `[]`, `{"status":"satisfied"}`, now}},
				}, nil
			case strings.Contains(ql, `from "skill_executions"`):
				return &sksRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_record_id", "skill_id", "skill_version_id", "script_path", "parameters_sha256", "status", "log_object_key", "created_at"},
					data: [][]driver.Value{{"e1", "r1", "s1", "tc1", "sk1", "v1", "scripts/run.py", "h", "succeeded", execLogKey, now}},
				}, nil
			default:
				return &sksRows{}, nil
			}
		},
	}
	sksMu.Unlock()
	t.Cleanup(func() { sksMu.Lock(); delete(sksHs, t.Name()); sksMu.Unlock() })

	sqlDB, _ := sql.Open("skill_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
	_ = store.PutBytes(context.Background(), execLogKey, []byte("log line 1"), "text/plain")

	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	sm := skillrepository.NewSkillRepository(db)
	vm := skillrepository.NewSkillVersionRepository(db)
	em := skillrepository.NewSkillExecutionRepository(db)
	svc := NewSkillService(db, sm, vm, em, accSvc, store)
	psvc := NewPersonalSkillService(db, sm, vm)

	admin := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	member := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}

	// version_requests helpers
	if _, err := resolveSkillSlug("BAD SLUG", "Name", "skl_12345678"); err == nil {
		t.Fatal("expected invalid slug")
	}
	if s, err := resolveSkillSlug("", "My Skill!!", "skl_12345678"); err != nil || !strings.HasPrefix(s, "my-skill-") {
		t.Fatalf("resolveSkillSlug auto failed: %q %v", s, err)
	}
	if s, err := resolveSkillSlug("", "中文", "skl_12345678"); err != nil || !strings.HasPrefix(s, "skill-") {
		t.Fatalf("resolveSkillSlug fallback failed: %q %v", s, err)
	}
	if _, err := newVersionRequest("op", "", "u1", ""); err == nil {
		t.Fatal("expected idempotency_key_invalid")
	}

	// Admin permission check
	if _, err := svc.ListAdmin(member); err == nil {
		t.Fatal("expected forbidden")
	}

	// UserDirectory & ListAdmin & ListReadableEnabledSkillsForUser
	if res, err := svc.UserDirectory(admin); err != nil || len(res.Items) != 1 {
		t.Fatalf("UserDirectory failed: %+v %v", res, err)
	}
	if res, err := svc.ListAdmin(admin); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListAdmin failed: %+v %v", res, err)
	}
	if skills, vmap, err := svc.ListReadableEnabledSkillsForUser("admin1"); err != nil || len(skills) != 1 || len(vmap) != 1 {
		t.Fatalf("ListReadableEnabledSkillsForUser failed")
	}

	// ImportPackage (valid + slug conflict + invalid scope)
	zipBytes := makeTestSkillZip(t, "demo-skill")
	if res, err := svc.ImportPackage(context.Background(), admin, zipBytes, "idem-1", nil, "company", nil, nil); err != nil || res.Slug != "demo-skill" {
		t.Fatalf("ImportPackage failed: %+v %v", res, err)
	}
	if _, err := svc.ImportPackage(context.Background(), admin, zipBytes, "idem-2", nil, "bad-scope", nil, nil); err == nil {
		t.Fatal("expected visibility_scope_invalid")
	}
	slugCount = 1
	if _, err := svc.ImportPackage(context.Background(), admin, zipBytes, "idem-3", nil, "company", nil, nil); err == nil {
		t.Fatal("expected skill_slug_conflict")
	}
	slugCount = 0

	// ParseAdminMarkdown & CreateAdminMarkdown
	if res, err := svc.ParseAdminMarkdown(admin, "demo.md", []byte("# Guide")); err != nil || res.Slug != "demo" {
		t.Fatalf("ParseAdminMarkdown failed: %+v %v", res, err)
	}
	if res, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "md-skill", Name: "MD", Description: "Desc", Guide: "Body", Scope: "company",
	}, "idem-md-1"); err != nil || res.Slug != "md-skill" {
		t.Fatalf("CreateAdminMarkdown failed: %+v %v", res, err)
	}

	// PublishAdminPackageVersion (valid + slug mismatch + revision conflict)
	if res, err := svc.PublishAdminPackageVersion(context.Background(), admin, "sk1", zipBytes, "idem-pv-1", nil, nil, 1); err != nil || res.ID != "sk1" {
		t.Fatalf("PublishAdminPackageVersion failed: %+v %v", res, err)
	}
	if _, err := svc.PublishAdminPackageVersion(context.Background(), admin, "sk1", makeTestSkillZip(t, "other-slug"), "idem-pv-2", nil, nil, 1); err == nil {
		t.Fatal("expected skill_slug_mismatch")
	}
	if _, err := svc.PublishAdminPackageVersion(context.Background(), admin, "sk1", zipBytes, "idem-pv-3", nil, nil, 99); err == nil {
		t.Fatal("expected skill_revision_conflict")
	}

	// PublishAdminMarkdownVersion (format mismatch then valid)
	if _, err := svc.PublishAdminMarkdownVersion(admin, "sk1", &skillmodel.AdminSkillMarkdownVersionRequest{
		Name: "N", Description: "D", Guide: "G", ExpectedRevision: 1,
	}, "idem-mv-1"); err == nil {
		t.Fatal("expected skill_format_mismatch")
	}
	skillFormat = "markdown"
	if res, err := svc.PublishAdminMarkdownVersion(admin, "sk1", &skillmodel.AdminSkillMarkdownVersionRequest{
		Name: "N", Description: "D", Guide: "G", ExpectedRevision: 1,
	}, "idem-mv-2"); err != nil || res.ID != "sk1" {
		t.Fatalf("PublishAdminMarkdownVersion failed: %+v %v", res, err)
	}

	// GetAdminDetails, ListVersions, GetVersion, ConfigureSkill
	if res, err := svc.GetAdminDetails(admin, "sk1"); err != nil || res.ID != "sk1" {
		t.Fatalf("GetAdminDetails failed: %v", err)
	}
	if res, err := svc.ListVersions(admin, "sk1", 1, 20); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListVersions failed: %v", err)
	}
	if res, err := svc.GetVersion(admin, "sk1", "v1"); err != nil || res.ID != "v1" {
		t.Fatalf("GetVersion failed: %v", err)
	}
	tr, verID, sp := true, "v1", "Start"
	if res, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{
		Enabled: &tr, ScriptRequiresApproval: &tr, CurrentVersionID: &verID, Featured: &tr, StarterPrompt: &sp, ExpectedRevision: 1,
	}); err != nil || !res.Featured {
		t.Fatalf("ConfigureSkill failed: %+v %v", res, err)
	}

	// DeleteAdminSkill (company unsupported -> department succeeds)
	if err := svc.DeleteAdminSkill(admin, "sk1", 1); err == nil {
		t.Fatal("expected company_skill_delete_unsupported")
	}
	skillScope = "department"
	if err := svc.DeleteAdminSkill(admin, "sk1", 1); err != nil {
		t.Fatalf("DeleteAdminSkill department failed: %v", err)
	}

	// GetExecution & OpenExecutionLog
	if res, err := svc.GetExecution(admin, "tc1"); err != nil || res.ID != "e1" {
		t.Fatalf("GetExecution failed: %+v %v", res, err)
	}
	rc, err := svc.OpenExecutionLog(context.Background(), admin, "tc1")
	if err != nil {
		t.Fatalf("OpenExecutionLog failed: %v", err)
	}
	logBytes, _ := io.ReadAll(rc)
	_ = rc.Close()
	if string(logBytes) != "log line 1" {
		t.Fatalf("unexpected log: %q", string(logBytes))
	}

	// PersonalSkillService
	skillScope = "personal"
	if res, err := psvc.ListPersonal(member); err != nil || len(res.Items) != 1 {
		t.Fatalf("ListPersonal failed: %v", err)
	}
	if res, err := psvc.ParsePersonalDocument("p.md", []byte("Hello")); err != nil || res.Slug != "p" {
		t.Fatalf("ParsePersonalDocument failed: %v", err)
	}
	if res, err := psvc.CreatePersonal(member, &skillmodel.SkillPersonalCreateRequest{
		Slug: "p-skill", Name: "P", Description: "D", Guide: "G",
	}, "idem-p-1"); err != nil || res.Slug != "p-skill" {
		t.Fatalf("CreatePersonal failed: %+v %v", res, err)
	}
	if res, err := psvc.GetPersonal(member, "sk1"); err != nil || res.ID != "sk1" {
		t.Fatalf("GetPersonal failed: %v", err)
	}
	if res, err := psvc.PublishPersonalVersion(member, "sk1", &skillmodel.SkillPersonalVersionRequest{
		Name: "P2", Description: "D2", Guide: "G2", ExpectedRevision: 1,
	}, "idem-p-2"); err != nil || res.ID != "sk1" {
		t.Fatalf("PublishPersonalVersion failed: %v", err)
	}
	fl := false
	if res, err := psvc.TogglePersonal(member, "sk1", &skillmodel.SkillPersonalToggleRequest{
		Enabled: &fl, StarterPrompt: &sp, ExpectedRevision: 1,
	}); err != nil || res.Enabled {
		t.Fatalf("TogglePersonal failed: %v", err)
	}
	if err := psvc.DeletePersonal(member, "sk1", 1); err != nil {
		t.Fatalf("DeletePersonal failed: %v", err)
	}
}
