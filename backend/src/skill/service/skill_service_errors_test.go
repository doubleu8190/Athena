package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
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

var (
	skErrOnce sync.Once
	skErrMu   sync.Mutex
	skErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type skErrDrv struct{}

func (d *skErrDrv) Open(dsn string) (driver.Conn, error) {
	skErrMu.Lock()
	fn := skErrHs[dsn]
	skErrMu.Unlock()
	return &skErrConn{fn: fn}, nil
}

type skErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *skErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *skErrConn) Close() error                        { return nil }
func (c *skErrConn) Begin() (driver.Tx, error)           { return &sksTx{}, nil }
func (c *skErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sksTx{}, nil
}
func (c *skErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return sksRes{n: 1}, nil
}
func (c *skErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &sksRows{}, nil
}

func TestSkillServiceDBErrorsAndEdges(t *testing.T) {
	skErrOnce.Do(func() { sql.Register("skill_svc_err_pg", &skErrDrv{}) })
	dbErr := errors.New("db boom")
	now := time.Now().UTC().Truncate(time.Second)
	mode := "err"

	skErrMu.Lock()
	skErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if mode == "empty" {
			if strings.Contains(ql, `from "users"`) {
				return &sksRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			}
			return &sksRows{cols: []string{"id"}}, nil
		}
		if mode == "dept_ok" {
			switch {
			case strings.Contains(ql, "count(*)"):
				return &sksRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sksRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &sksRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, `from "skill_executions"`):
				return &sksRows{
					cols: []string{"id", "run_id", "session_id", "tool_call_record_id", "skill_id", "skill_version_id", "script_path", "parameters_sha256", "status", "log_object_key", "created_at"},
					data: [][]driver.Value{{"e1", "r1", "s1", "tc1", "sk1", "v1", "scripts/run.py", "h", "succeeded", nil, now}},
				}, nil
			case strings.Contains(ql, `from "skills"`):
				return &sksRows{
					cols: []string{"id", "slug", "scope", "owner_department_id", "current_version_id", "enabled", "format", "revision", "created_at", "updated_at"},
					data: [][]driver.Value{{"sk1", "demo-skill", "department", "d1", "v1", true, "package", int64(1), now, now}},
				}, nil
			default:
				return &sksRows{cols: []string{"id"}}, nil
			}
		}
		return &sksRows{cols: []string{"id"}}, nil
	}
	skErrMu.Unlock()
	t.Cleanup(func() { skErrMu.Lock(); delete(skErrHs, t.Name()); skErrMu.Unlock() })

	sqlDB, _ := sql.Open("skill_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newTestMemStorage(t)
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
	zipBytes := makeTestSkillZip(t, "demo-skill")

	// DB error propagation
	if _, err := svc.UserDirectory(admin); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ListAdmin(admin); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ImportPackage(context.Background(), admin, zipBytes, "idem-1", nil, "company", nil, nil); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "md1", Name: "M", Description: "D", Guide: "G", Scope: "company",
	}, "idem-2"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.PublishAdminPackageVersion(context.Background(), admin, "sk1", zipBytes, "idem-3", nil, nil, 1); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.PublishAdminMarkdownVersion(admin, "sk1", &skillmodel.AdminSkillMarkdownVersionRequest{
		Name: "N", Description: "D", Guide: "G", ExpectedRevision: 1,
	}, "idem-4"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.GetAdminDetails(admin, "sk1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ListVersions(admin, "sk1", 1, 10); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.GetVersion(admin, "sk1", "v1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{ExpectedRevision: 1}); err == nil {
		t.Fatal("expected db err")
	}
	if err := svc.DeleteAdminSkill(admin, "sk1", 1); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.GetExecution(admin, "tc1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := svc.OpenExecutionLog(context.Background(), admin, "tc1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, _, err := svc.ListReadableEnabledSkillsForUser("admin1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := psvc.ListPersonal(member); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := psvc.CreatePersonal(member, &skillmodel.SkillPersonalCreateRequest{
		Slug: "p1", Name: "P", Description: "D", Guide: "G",
	}, "idem-p1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := psvc.GetPersonal(member, "sk1"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := psvc.PublishPersonalVersion(member, "sk1", &skillmodel.SkillPersonalVersionRequest{
		Name: "P", Description: "D", Guide: "G", ExpectedRevision: 1,
	}, "idem-p2"); err == nil {
		t.Fatal("expected db err")
	}
	if _, err := psvc.TogglePersonal(member, "sk1", &skillmodel.SkillPersonalToggleRequest{ExpectedRevision: 1}); err == nil {
		t.Fatal("expected db err")
	}
	if err := psvc.DeletePersonal(member, "sk1", 1); err == nil {
		t.Fatal("expected db err")
	}

	// Not found branches
	mode = "empty"
	if _, err := svc.GetAdminDetails(admin, "sk1"); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := svc.ListVersions(admin, "sk1", 0, 10); err == nil {
		t.Fatal("expected invalid page")
	}
	if _, err := svc.ListVersions(admin, "sk1", 1, 10); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := svc.GetVersion(admin, "sk1", "v1"); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := svc.ConfigureSkill(admin, "sk1", nil); err == nil {
		t.Fatal("expected invalid req")
	}
	if _, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{ExpectedRevision: 1}); err == nil {
		t.Fatal("expected not found")
	}
	if err := svc.DeleteAdminSkill(admin, "sk1", 1); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := svc.GetExecution(admin, "tc1"); err == nil {
		t.Fatal("expected not found")
	}
	if _, err := svc.CreateAdminMarkdown(admin, nil, "idem-nil"); err == nil {
		t.Fatal("expected invalid req")
	}
	if _, err := svc.PublishAdminMarkdownVersion(admin, "sk1", nil, "idem-nil"); err == nil {
		t.Fatal("expected invalid req")
	}
	if _, err := psvc.CreatePersonal(member, nil, "idem-nil"); err == nil {
		t.Fatal("expected invalid req")
	}
	if _, err := psvc.PublishPersonalVersion(member, "sk1", nil, "idem-nil"); err == nil {
		t.Fatal("expected invalid req")
	}
	if _, err := psvc.TogglePersonal(member, "sk1", nil); err == nil {
		t.Fatal("expected invalid req")
	}

	// Department scope with grants on ImportPackage & OpenExecutionLog with nil log_object_key
	mode = "dept_ok"
	deptID := "d1"
	if _, err := svc.ImportPackage(context.Background(), admin, zipBytes, "idem-dept-1", nil, "department", &deptID, []skillmodel.VisibilityGrantDTO{
		{TargetType: "department", TargetID: "d1", IncludeSubdepartments: true},
	}); err != nil {
		t.Fatalf("ImportPackage dept failed: %v", err)
	}
	if _, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "md-dept", Name: "MD", Description: "D", Guide: "G", Scope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []skillmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1"}},
	}, "idem-dept-2"); err != nil {
		t.Fatalf("CreateAdminMarkdown dept failed: %v", err)
	}
	if _, err := svc.OpenExecutionLog(context.Background(), admin, "tc1"); err == nil {
		t.Fatal("expected log not found when log_object_key is nil")
	}
}
