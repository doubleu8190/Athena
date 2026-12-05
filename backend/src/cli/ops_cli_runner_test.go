package cli

import (
	"context"
	"testing"
	"time"

	"athena-golang/src/storage"
)

type fakeMaintenanceStorage struct {
	items   map[string][]storage.ObjectItem
	deleted []string
}

func (f *fakeMaintenanceStorage) List(_ context.Context, prefix, startAfter string, maxItems int) ([]storage.ObjectItem, error) {
	all := f.items[prefix]
	var out []storage.ObjectItem
	for _, it := range all {
		if startAfter != "" && it.ObjectKey <= startAfter {
			continue
		}
		out = append(out, it)
		if len(out) >= maxItems {
			break
		}
	}
	return out, nil
}

func (f *fakeMaintenanceStorage) Delete(_ context.Context, key string) error {
	f.deleted = append(f.deleted, key)
	return nil
}

type fakeRefLookup struct {
	referenced map[string]bool
}

func (f *fakeRefLookup) FindReferencedObjectKeys(keys []string) ([]string, error) {
	var out []string
	for _, k := range keys {
		if f.referenced[k] {
			out = append(out, k)
		}
	}
	return out, nil
}

func TestExecuteFileMaintenanceDryRunAndExecute(t *testing.T) {
	now := time.Date(2026, 12, 5, 12, 0, 0, 0, time.UTC)
	oldTime := now.Add(-48 * time.Hour)
	newTime := now.Add(-1 * time.Hour)

	st := &fakeMaintenanceStorage{
		items: map[string][]storage.ObjectItem{
			"session-files/": {
				{ObjectKey: "session-files/orphan-old.txt", SizeBytes: 10, LastModified: &oldTime},
				{ObjectKey: "session-files/active-old.txt", SizeBytes: 10, LastModified: &oldTime},
				{ObjectKey: "session-files/recent-new.txt", SizeBytes: 10, LastModified: &newTime},
			},
			"skills/": {
				{ObjectKey: "skills/orphan-pkg.zip", SizeBytes: 20, LastModified: &oldTime},
			},
		},
	}
	refs := &fakeRefLookup{
		referenced: map[string]bool{
			"session-files/active-old.txt": true,
		},
	}

	dry, err := executeFileMaintenance(context.Background(), st, refs, now, 86400, 100, 10, false)
	if err != nil {
		t.Fatalf("dry-run failed: %v", err)
	}
	if dry.Mode != "dry-run" || dry.ExaminedCount != 4 || dry.CandidateCount != 3 || dry.ReferencedCount != 1 || dry.EligibleCount != 2 || dry.DeletedCount != 0 {
		t.Fatalf("unexpected dry-run counters: %+v", dry)
	}
	if len(st.deleted) != 0 {
		t.Fatalf("dry-run should not delete objects, got %v", st.deleted)
	}

	execRes, err := executeFileMaintenance(context.Background(), st, refs, now, 86400, 100, 10, true)
	if err != nil {
		t.Fatalf("execute failed: %v", err)
	}
	if execRes.Mode != "execute" || execRes.DeletedCount != 2 || execRes.FailedCount != 0 {
		t.Fatalf("unexpected execute counters: %+v", execRes)
	}
	if len(st.deleted) != 2 {
		t.Fatalf("expected 2 deleted keys, got %v", st.deleted)
	}
}
