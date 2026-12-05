package service

import (
	"database/sql"
	"database/sql/driver"
	"strings"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	sprepository "athena-golang/src/systemprompt/repository"
	spmodel "athena-golang/src/systemprompt/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestSystemPromptServiceFinalBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sessFound := false
	userRole := "member"
	settingFound := true
	verFound := true
	sourceVerMissing := false
	verCalls := 0

	spsOnce.Do(func() { sql.Register("sp_svc_mock_pg", &spsDrv{}) })
	spsMu.Lock()
	spsHs[t.Name()] = &spsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				if !sessFound {
					return &spsRows{cols: []string{"id"}}, nil
				}
				return &spsRows{cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"}, data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}}}, nil
			case strings.Contains(ql, `from "users"`):
				return &spsRows{cols: []string{"id", "status", "role", "created_at", "updated_at"}, data: [][]driver.Value{{"admin1", "active", userRole, now, now}}}, nil
			case strings.Contains(ql, "system_prompt_settings"):
				if !settingFound {
					return &spsRows{cols: []string{"kind"}}, nil
				}
				return &spsRows{cols: []string{"kind", "current_version_id"}, data: [][]driver.Value{{"main", "v1"}}}, nil
			default:
				verCalls++
				if !verFound || (sourceVerMissing && verCalls == 2) {
					return &spsRows{cols: []string{"id"}}, nil
				}
				return &spsRows{cols: []string{"id", "kind", "content", "created_at"}, data: [][]driver.Value{{"v1", "main", "Current", now}}}, nil
			}
		},
	}
	spsMu.Unlock()
	t.Cleanup(func() { spsMu.Lock(); delete(spsHs, t.Name()); spsMu.Unlock() })

	sqlDB, _ := sql.Open("sp_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSystemPromptService(
		db,
		sprepository.NewSystemPromptVersionRepository(db),
		sprepository.NewSystemPromptSettingRepository(db),
		authrepository.NewAuthSessionRepository(db),
		orgrepository.NewUserRepository(db),
	)
	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	txt := "New prompt"

	// requireSuperAdmin: session missing -> forbidden; user not super_admin -> forbidden
	if _, err := svc.GetCurrent(actor, "main"); err == nil {
		t.Fatal("expected forbidden when session missing")
	}
	sessFound = true
	if _, err := svc.GetCurrent(actor, "main"); err == nil {
		t.Fatal("expected forbidden when db user is member")
	}
	userRole = "super_admin"

	// GetCurrentInternal when version missing
	verFound = false
	if _, err := svc.GetCurrentInternal("main"); err == nil {
		t.Fatal("expected unavailable when current version missing")
	}
	// Save & Restore when current version missing
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected unavailable on Save when current version missing")
	}
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected unavailable on Restore when current version missing")
	}

	// Save & Restore when setting missing
	verFound = true
	settingFound = false
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected unavailable on Save when setting missing")
	}
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected unavailable on Restore when setting missing")
	}
	settingFound = true

	// Save & Restore invalid ExpectedCurrentVersionID
	if _, err := svc.Save(actor, "main", spmodel.SystemPromptSaveRequest{Content: &txt, ExpectedCurrentVersionID: ""}); err == nil {
		t.Fatal("expected version invalid on Save")
	}
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v1", ExpectedCurrentVersionID: ""}); err == nil {
		t.Fatal("expected version invalid on Restore")
	}

	// Restore when source version not found
	verCalls = 0
	sourceVerMissing = true
	if _, err := svc.Restore(actor, "main", spmodel.SystemPromptRestoreRequest{SourceVersionID: "v_missing", ExpectedCurrentVersionID: "v1"}); err == nil {
		t.Fatal("expected system_prompt_not_found on Restore")
	}
}
