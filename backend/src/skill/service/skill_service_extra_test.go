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

func TestSkillServiceIdempotencyGrantsAndErrorBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	idempMode := "none" // none | conflict | match
	matchFP := ""
	matchTarget := ""
	skillScope := "department"
	skillFormat := "markdown"

	sksOnce.Do(func() { sql.Register("skill_svc_mock_pg", &sksDrv{}) })
	sksMu.Lock()
	sksHs[t.Name()] = &sksH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "coalesce(max(ordinal)"):
				return &sksRows{cols: []string{"coalesce"}, data: [][]driver.Value{{int64(2)}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &sksRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &sksRows{cols: []string{"id", "role", "status"}, data: [][]driver.Value{{"admin1", "super_admin", "active"}}}, nil
			case strings.Contains(ql, `from "departments"`):
				return &sksRows{cols: []string{"id", "name", "status"}, data: [][]driver.Value{{"d1", "Eng", "active"}}}, nil
			case strings.Contains(ql, `from "skills"`):
				return &sksRows{
					cols: []string{"id", "slug", "scope", "owner_id", "owner_department_id", "current_version_id", "enabled", "format", "revision", "created_at", "updated_at"},
					data: [][]driver.Value{{"sk1", "demo-skill", skillScope, "u1", "d1", "v1", true, skillFormat, int64(2), now, now}},
				}, nil
			case strings.Contains(ql, `from "skill_versions"`):
				if strings.Contains(ql, "idempotency_key") {
					if idempMode == "none" {
						return &sksRows{cols: []string{"id"}}, nil
					}
					fp := "wrong_fp"
					if idempMode == "match" {
						fp = matchFP
					}
					return &sksRows{
						cols: []string{"id", "skill_id", "ordinal", "label", "guide", "manifest", "request_fingerprint", "request_target_skill_id", "created_at"},
						data: [][]driver.Value{{"v1", "sk1", int64(1), "v1", "G", `{"slug":"demo-skill","name":"Demo"}`, fp, matchTarget, now}},
					}, nil
				}
				return &sksRows{
					cols: []string{"id", "skill_id", "ordinal", "label", "guide", "manifest", "created_at"},
					data: [][]driver.Value{{"v1", "sk1", int64(1), "v1", "G", `{"slug":"demo-skill","name":"Demo"}`, now}},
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
	accSvc := accservice.NewAccessPolicyService(
		db, orgrepository.NewUserRepository(db), orgrepository.NewDepartmentRepository(db),
		orgrepository.NewUserDepartmentRepository(db), orgrepository.NewDeptAdminScopeRepository(db),
		accrepository.NewResourceVisibilityGrantRepository(db),
	)
	sm := skillrepository.NewSkillRepository(db)
	vm := skillrepository.NewSkillVersionRepository(db)
	svc := NewSkillService(db, sm, vm, skillrepository.NewSkillExecutionRepository(db), accSvc, store)
	psvc := NewPersonalSkillService(db, sm, vm)
	admin := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	member := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}

	// Department grants valid + invalid
	deptID := "d1"
	reqMD := &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "dept-md", Name: "Dept MD", Description: "Desc", Guide: "Guide", Scope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []skillmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1", IncludeSubdepartments: true}},
	}
	if res, err := svc.CreateAdminMarkdown(admin, reqMD, "idem-dept-1"); err != nil || res.Scope != "department" {
		t.Fatalf("CreateAdminMarkdown department failed: %+v %v", res, err)
	}
	if _, err := svc.CreateAdminMarkdown(admin, &skillmodel.AdminSkillMarkdownCreateRequest{
		Slug: "bad-g", Name: "N", Description: "D", Guide: "G", Scope: "department", OwnerDepartmentID: &deptID,
		VisibilityGrants: []skillmodel.VisibilityGrantDTO{{TargetType: "bad", TargetID: "d1"}},
	}, "idem-bad-1"); err == nil {
		t.Fatal("expected visibility_grant_invalid")
	}

	// Idempotency conflict & match replay on CreateAdminMarkdown
	idempMode = "conflict"
	if _, err := svc.CreateAdminMarkdown(admin, reqMD, "idem-dept-1"); err == nil {
		t.Fatal("expected idempotency_key_conflict")
	}
	vr, _ := newVersionRequest("import", "idem-dept-1", "admin1", "", reqMD)
	matchFP = vr.fingerprint
	matchTarget = ""
	idempMode = "match"
	if res, err := svc.CreateAdminMarkdown(admin, reqMD, "idem-dept-1"); err != nil || res.ID != "sk1" {
		t.Fatalf("CreateAdminMarkdown idempotency replay failed: %+v %v", res, err)
	}

	// Idempotency replay on PublishAdminMarkdownVersion & ImportPackage
	mvReq := &skillmodel.AdminSkillMarkdownVersionRequest{Name: "N", Description: "D", Guide: "G", ExpectedRevision: 2}
	vr2, _ := newVersionRequest("add_version", "idem-mv-1", "admin1", "sk1", mvReq)
	matchFP = vr2.fingerprint
	matchTarget = "sk1"
	if res, err := svc.PublishAdminMarkdownVersion(admin, "sk1", mvReq, "idem-mv-1"); err != nil || res.ID != "sk1" {
		t.Fatalf("PublishAdminMarkdownVersion replay failed: %v", err)
	}

	// ConfigureSkill with VisibilityGrants + revision conflict
	idempMode = "none"
	if _, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{ExpectedRevision: 99}); err == nil {
		t.Fatal("expected revision conflict")
	}
	if res, err := svc.ConfigureSkill(admin, "sk1", &skillmodel.SkillConfigurationRequest{
		ExpectedRevision: 2,
		VisibilityGrants: []skillmodel.VisibilityGrantDTO{{TargetType: "department", TargetID: "d1"}},
	}); err != nil || res.ID != "sk1" {
		t.Fatalf("ConfigureSkill grants failed: %v", err)
	}

	// DeleteAdminSkill revision conflict
	if err := svc.DeleteAdminSkill(admin, "sk1", 99); err == nil {
		t.Fatal("expected revision conflict")
	}

	// PersonalSkillService idempotency replay + revision conflict + invalid label
	skillScope = "personal"
	badLbl := "bad\x01label"
	if _, err := psvc.PublishPersonalVersion(member, "sk1", &skillmodel.SkillPersonalVersionRequest{
		Name: "P", Description: "D", Guide: "G", Label: &badLbl, ExpectedRevision: 2,
	}, "idem-p-lbl"); err == nil {
		t.Fatal("expected skill_version_label_invalid")
	}
	if _, err := psvc.TogglePersonal(member, "sk1", &skillmodel.SkillPersonalToggleRequest{ExpectedRevision: 99}); err == nil {
		t.Fatal("expected revision conflict")
	}
	if err := psvc.DeletePersonal(member, "sk1", 99); err == nil {
		t.Fatal("expected revision conflict")
	}
	pReq := &skillmodel.SkillPersonalCreateRequest{Slug: "p1", Name: "P", Description: "D", Guide: "G"}
	vrP, _ := newVersionRequest("personal_create", "idem-p-1", "u1", "", pReq)
	matchFP = vrP.fingerprint
	matchTarget = ""
	idempMode = "match"
	if res, err := psvc.CreatePersonal(member, pReq, "idem-p-1"); err != nil || res.ID != "sk1" {
		t.Fatalf("CreatePersonal replay failed: %v", err)
	}
	_ = context.Background()
}
