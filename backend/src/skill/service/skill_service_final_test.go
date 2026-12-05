package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"strings"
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

func TestSkillServiceFinalBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	skillScope := "company"
	skillFormat := "markdown"
	slugCount := int64(0)
	verFound := true
	idempFound := false

	sksOnce.Do(func() { sql.Register("skill_svc_mock_pg", &sksDrv{}) })
	sksMu.Lock()
	sksHs[t.Name()] = &sksH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &sksRows{cols: []string{"count"}, data: [][]driver.Value{{slugCount}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sksRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &sksRows{
					cols: []string{"id", "slug", "scope", "owner_id", "current_version_id", "enabled", "format", "revision", "created_at", "updated_at"},
					data: [][]driver.Value{{"sk1", "demo-skill", skillScope, "u1", "v1", true, skillFormat, int64(2), now, now}},
				}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				if strings.Contains(ql, "idempotency_key") && !idempFound {
					return &sksRows{cols: []string{"id"}}, nil
				}
				if !verFound {
					return &sksRows{cols: []string{"id"}}, nil
				}
				return &sksRows{
					cols: []string{"id", "skill_id", "ordinal", "label", "guide", "manifest", "dependency_requirements", "dependency_check", "created_at"},
					data: [][]driver.Value{{"v1", "sk1", int64(1), "v1", "Guide", `{"slug":"demo-skill","name":"Demo","description":"Desc"}`, `[]`, `{"status":"satisfied"}`, now}},
				}, nil
			default:
				return &sksRows{cols: []string{"id"}}, nil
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

	// Non-admin forbidden across admin endpoints
	if _, err := svc.ImportPackage(context.Background(), member, zipBytes, "k1", nil, "company", nil, nil); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.CreateAdminMarkdown(member, &skillmodel.AdminSkillMarkdownCreateRequest{}, "k1"); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.PublishAdminPackageVersion(context.Background(), member, "sk1", zipBytes, "k1", nil, nil, 2); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.PublishAdminMarkdownVersion(member, "sk1", &skillmodel.AdminSkillMarkdownVersionRequest{}, "k1"); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.GetAdminDetails(member, "sk1"); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.ListVersions(member, "sk1", 1, 10); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.GetVersion(member, "sk1", "v1"); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.ConfigureSkill(member, "sk1", &skillmodel.SkillConfigurationRequest{}); err == nil {
		t.Fatal("expected forbidden")
	}
	if err := svc.DeleteAdminSkill(member, "sk1", 2); err == nil {
		t.Fatal("expected forbidden")
	}
	if _, err := svc.GetExecution(member, "tc1"); err == nil {
		t.Fatal("expected forbidden")
	}

	// Invalid zip & format mismatch on PublishAdminPackageVersion
	if _, err := svc.ImportPackage(context.Background(), admin, []byte("not-zip"), "k1", nil, "company", nil, nil); err == nil {
		t.Fatal("expected invalid zip")
	}
	if _, err := svc.PublishAdminPackageVersion(context.Background(), admin, "sk1", zipBytes, "k1", nil, nil, 2); err == nil {
		t.Fatal("expected skill_format_mismatch for markdown skill")
	}

	// CreateAdminMarkdown validation: invalid scope, empty fields
	if _, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "s1", Name: "N", Description: "D", Guide: "G", Scope: "bad",
	}, "k1"); err == nil {
		t.Fatal("expected invalid scope")
	}
	if _, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "s1", Name: "", Description: "D", Guide: "G", Scope: "company",
	}, "k1"); err == nil {
		t.Fatal("expected invalid name")
	}

	// Revision conflicts on PublishAdminMarkdownVersion, ConfigureSkill, DeleteAdminSkill
	if _, err := svc.PublishAdminMarkdownVersion(admin, "sk1", &skillmodel.AdminSkillMarkdownVersionRequest{
		Name: "N", Description: "D", Guide: "G", ExpectedRevision: 99,
	}, "k1"); err == nil {
		t.Fatal("expected revision conflict")
	}
	if _, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{ExpectedRevision: 99}); err == nil {
		t.Fatal("expected revision conflict on ConfigureSkill")
	}
	verFound = false
	badVer := "v_missing"
	if _, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{CurrentVersionID: &badVer, ExpectedRevision: 2}); err == nil {
		t.Fatal("expected version not found on ConfigureSkill")
	}
	verFound = true
	skillScope = "department"
	if err := svc.DeleteAdminSkill(admin, "sk1", 99); err == nil {
		t.Fatal("expected revision conflict on DeleteAdminSkill")
	}

	// PersonalSkillService: slug conflict, revision conflicts
	skillScope = "personal"
	slugCount = 1
	if _, err := psvc.CreatePersonal(member, &skillmodel.SkillPersonalCreateRequest{
		Slug: "demo-skill", Name: "N", Description: "D", Guide: "G",
	}, "kp1"); err == nil {
		t.Fatal("expected personal slug conflict")
	}
	slugCount = 0
	if _, err := psvc.PublishPersonalVersion(member, "sk1", &skillmodel.SkillPersonalVersionRequest{
		Name: "N", Description: "D", Guide: "G", ExpectedRevision: 99,
	}, "kp2"); err == nil {
		t.Fatal("expected revision conflict on PublishPersonalVersion")
	}
	if _, err := psvc.TogglePersonal(member, "sk1", &skillmodel.SkillPersonalToggleRequest{ExpectedRevision: 99}); err == nil {
		t.Fatal("expected revision conflict on TogglePersonal")
	}
	if err := psvc.DeletePersonal(member, "sk1", 99); err == nil {
		t.Fatal("expected revision conflict on DeletePersonal")
	}
}
