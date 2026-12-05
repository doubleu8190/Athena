package cli

import (
	"context"
	"errors"
	"testing"
	"time"

	"athena-golang/src/config"
	"athena-golang/src/storage"
)

type fakeMaintStorage struct {
	pages     map[string][]storage.ObjectItem
	listErr   error
	deleteErr map[string]error
	deleted   []string
}

func (f *fakeMaintStorage) List(_ context.Context, prefix, startAfter string, maxItems int) ([]storage.ObjectItem, error) {
	if f.listErr != nil {
		return nil, f.listErr
	}
	if startAfter != "" {
		return nil, nil
	}
	return f.pages[prefix], nil
}

func (f *fakeMaintStorage) Delete(_ context.Context, key string) error {
	if f.deleteErr != nil && f.deleteErr[key] != nil {
		return f.deleteErr[key]
	}
	f.deleted = append(f.deleted, key)
	return nil
}

type fakeMaintRefs struct {
	refs []string
	err  error
}

func (f *fakeMaintRefs) FindReferencedObjectKeys(keys []string) ([]string, error) {
	if f.err != nil {
		return nil, f.err
	}
	return f.refs, nil
}

func TestOpsCliValidationAndMaintenance(t *testing.T) {
	// RunBootstrapSuperAdmin validation errors
	t.Setenv("ATHENA_SUPER_ADMIN_PASSWORD", "")
	if err := RunBootstrapSuperAdmin([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag parse error")
	}
	if err := RunBootstrapSuperAdmin([]string{"--email", ""}); err == nil {
		t.Fatal("expected email/password required error")
	}
	// RunPromoteAdmin flag parse error
	if err := RunPromoteAdmin([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag parse error")
	}
	// RunFileMaintenance validation errors
	if err := RunFileMaintenance([]string{"--unknown-flag"}); err == nil {
		t.Fatal("expected flag error")
	}
	if err := RunFileMaintenance([]string{"--execute"}); err == nil {
		t.Fatal("expected confirm-all-writers-stopped error")
	}
	if err := RunFileMaintenance([]string{"--retention-seconds", "10"}); err == nil {
		t.Fatal("expected grace period error")
	}
	if err := RunFileMaintenance([]string{"--page-size", "0"}); err == nil {
		t.Fatal("expected page size error")
	}
	if err := RunFileMaintenance([]string{"--delete-batch-size", "0"}); err == nil {
		t.Fatal("expected delete batch size error")
	}

	now := time.Now().UTC()
	old := now.Add(-48 * time.Hour)
	recent := now.Add(-1 * time.Hour)

	// executeFileMaintenance: dry-run
	st := &fakeMaintStorage{
		pages: map[string][]storage.ObjectItem{
			"session-files/": {
				{ObjectKey: "session-files/old-orphan", LastModified: &old},
				{ObjectKey: "session-files/old-ref", LastModified: &old},
				{ObjectKey: "session-files/recent", LastModified: &recent},
			},
		},
	}
	refs := &fakeMaintRefs{refs: []string{"session-files/old-ref"}}
	cDry, err := executeFileMaintenance(context.Background(), st, refs, now, minRetentionSeconds, 100, 1, false)
	if err != nil || cDry.Mode != "dry-run" || cDry.ExaminedCount != 3 || cDry.CandidateCount != 2 || cDry.ReferencedCount != 1 || cDry.EligibleCount != 1 || cDry.DeletedCount != 0 {
		t.Fatalf("dry-run unexpected: %+v %v", cDry, err)
	}

	// executeFileMaintenance: execute with 1 delete success and 1 delete failure
	st2 := &fakeMaintStorage{
		pages: map[string][]storage.ObjectItem{
			"session-files/": {
				{ObjectKey: "session-files/ok", LastModified: &old},
				{ObjectKey: "session-files/fail", LastModified: &old},
			},
		},
		deleteErr: map[string]error{"session-files/fail": errors.New("boom")},
	}
	cExec, err := executeFileMaintenance(context.Background(), st2, &fakeMaintRefs{}, now, minRetentionSeconds, 100, 1, true)
	if err != nil || cExec.Mode != "execute" || cExec.DeletedCount != 1 || cExec.FailedCount != 1 {
		t.Fatalf("execute unexpected: %+v %v", cExec, err)
	}

	// executeFileMaintenance: ref query error
	cRefErr, err := executeFileMaintenance(context.Background(), st, &fakeMaintRefs{err: errors.New("db down")}, now, minRetentionSeconds, 100, 10, false)
	if err != nil || cRefErr.FailedCount != 2 {
		t.Fatalf("ref error unexpected: %+v %v", cRefErr, err)
	}

	// executeFileMaintenance: list error
	if _, err := executeFileMaintenance(context.Background(), &fakeMaintStorage{listErr: errors.New("s3 down")}, refs, now, minRetentionSeconds, 100, 10, false); err == nil {
		t.Fatal("expected list error")
	}

	// buildOpsServices smoke check
	authSvc, orgSvc := buildOpsServices(&config.DBBundle{}, &config.AthenaProperties{})
	if authSvc == nil || orgSvc == nil {
		t.Fatal("buildOpsServices returned nil")
	}
}
