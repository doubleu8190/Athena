package cli

import (
	"testing"

	"athena-golang/src/config"
)

func TestOpsCliValidationAndBuildServices(t *testing.T) {
	t.Setenv("ATHENA_SUPER_ADMIN_PASSWORD", "")

	// Flag parse errors & required arg validation
	if err := RunBootstrapSuperAdmin([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag parse error")
	}
	if err := RunBootstrapSuperAdmin([]string{"--email", "admin@example.com"}); err == nil {
		t.Fatal("expected missing password error")
	}
	if err := RunPromoteAdmin([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag parse error")
	}
	if err := RunFileMaintenance([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag parse error")
	}
	if err := RunFileMaintenance([]string{"--execute"}); err == nil {
		t.Fatal("expected confirm-all-writers-stopped error")
	}
	if err := RunFileMaintenance([]string{"--retention-seconds", "10"}); err == nil {
		t.Fatal("expected grace period invalid")
	}
	if err := RunFileMaintenance([]string{"--page-size", "0"}); err == nil {
		t.Fatal("expected page size invalid")
	}
	if err := RunFileMaintenance([]string{"--delete-batch-size", "0"}); err == nil {
		t.Fatal("expected delete batch invalid")
	}

	// buildOpsServices wiring
	authSvc, orgSvc := buildOpsServices(&config.DBBundle{}, &config.AthenaProperties{})
	if authSvc == nil || orgSvc == nil {
		t.Fatal("expected non-nil ops services")
	}
}
