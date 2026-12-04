package cli

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"time"

	"athena-golang/src/config"

	"athena-golang/src/storage"
)

// ObjectReclamationResult 离线文件对象回收汇总（不含对象键与凭据）。
type ObjectReclamationResult struct {
	Mode             string `json:"mode"`
	ScannedCount     int    `json:"scanned_count"`
	CandidateCount   int    `json:"candidate_count"`
	DeletedCount     int    `json:"deleted_count"`
	FailedCount      int    `json:"failed_count"`
	RetentionSeconds int    `json:"retention_seconds"`
}

var fileObjectPrefixes = []string{"session-files/", "session-artifacts/", "skill-logs/"}

// RunFileMaintenance 对应 Athena_v2 cli.file_maintenance。
func RunFileMaintenance(args []string) error {
	fs := flag.NewFlagSet("file-maintenance", flag.ContinueOnError)
	execute := fs.Bool("execute", false, "delete unreferenced candidate objects")
	confirmStopped := fs.Bool("confirm-all-writers-stopped", false, "confirm all writers are stopped")
	retentionSec := fs.Int("retention-seconds", 86400, "minimum object age in seconds")
	_ = fs.Int("page-size", 1000, "page size")
	deleteBatch := fs.Int("delete-batch-size", 100, "max deletions per batch")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *execute && !*confirmStopped {
		return fmt.Errorf("--execute requires --confirm-all-writers-stopped")
	}

	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return err
	}
	if cfg.Storage == nil {
		return fmt.Errorf("storage_config_invalid")
	}
	ctx := context.Background()
	bundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return err
	}
	defer bundle.Close()

	store, err := storage.NewClient(cfg.Storage)
	if err != nil {
		return err
	}

	var referencedKeys []string
	if err := bundle.Gorm.WithContext(ctx).Table("session_files").Pluck("object_key", &referencedKeys).Error; err != nil {
		return err
	}
	var extractedKeys []string
	if err := bundle.Gorm.WithContext(ctx).Table("session_files").
		Where("extracted_text_key IS NOT NULL").
		Pluck("extracted_text_key", &extractedKeys).Error; err != nil {
		return err
	}
	var skillLogKeys []string
	if err := bundle.Gorm.WithContext(ctx).Table("skill_executions").
		Where("log_object_key IS NOT NULL").
		Pluck("log_object_key", &skillLogKeys).Error; err != nil {
		return err
	}

	refSet := make(map[string]struct{}, len(referencedKeys)+len(extractedKeys)+len(skillLogKeys))
	for _, k := range referencedKeys {
		refSet[k] = struct{}{}
	}
	for _, k := range extractedKeys {
		refSet[k] = struct{}{}
	}
	for _, k := range skillLogKeys {
		refSet[k] = struct{}{}
	}

	cutoff := time.Now().UTC().Add(-time.Duration(*retentionSec) * time.Second)
	res := ObjectReclamationResult{
		Mode:             "dry-run",
		RetentionSeconds: *retentionSec,
	}
	if *execute {
		res.Mode = "execute"
	}

	var candidates []string
	for _, prefix := range fileObjectPrefixes {
		objs, err := store.ListObjects(ctx, prefix)
		if err != nil {
			res.FailedCount++
			continue
		}
		for _, obj := range objs {
			res.ScannedCount++
			if _, ok := refSet[obj.Key]; ok {
				continue
			}
			if obj.LastModified.After(cutoff) {
				continue
			}
			candidates = append(candidates, obj.Key)
		}
	}
	res.CandidateCount = len(candidates)

	if *execute {
		limit := len(candidates)
		if *deleteBatch > 0 && *deleteBatch < limit {
			limit = *deleteBatch
		}
		for _, key := range candidates[:limit] {
			if err := store.DeleteObject(ctx, key); err != nil {
				res.FailedCount++
			} else {
				res.DeletedCount++
			}
		}
	}

	b, _ := json.Marshal(res)
	fmt.Println(string(b))
	if res.FailedCount > 0 {
		return fmt.Errorf("file maintenance completed with %d failures", res.FailedCount)
	}
	return nil
}
