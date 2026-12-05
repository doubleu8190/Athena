package cli

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"strings"
	"time"

	authrepository "athena-golang/src/auth/repository"
	authservice "athena-golang/src/auth/service"
	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
	"athena-golang/src/storage"
)

const (
	minRetentionSeconds = 86400
	maxPageSize         = 1000
	maxDeleteBatchSize  = 100
)

var fileObjectPrefixes = []string{
	"session-files/",
	"session-files-extracted/",
	"session-artifacts/",
	"skills/",
	"skill-logs/",
}

// RunBootstrapSuperAdmin 对应 OpsCliRunner 中的 bootstrap-super-admin 运维子命令。
func RunBootstrapSuperAdmin(args []string) error {
	fs := flag.NewFlagSet("bootstrap-super-admin", flag.ContinueOnError)
	email := fs.String("email", "", "super admin email")
	password := fs.String("password", "", "super admin password")
	passwordStdin := fs.Bool("password-stdin", false, "read password from stdin")
	displayName := fs.String("display-name", "", "display name")
	if err := fs.Parse(args); err != nil {
		return err
	}
	pwd := *password
	if *passwordStdin {
		line, err := bufio.NewReader(os.Stdin).ReadString('\n')
		if err != nil && !errors.Is(err, io.EOF) {
			return err
		}
		pwd = strings.TrimRight(line, "\r\n")
	}
	if pwd == "" {
		pwd = os.Getenv("ATHENA_SUPER_ADMIN_PASSWORD")
	}
	if strings.TrimSpace(*email) == "" || pwd == "" {
		return errors.New("email and password are required (via --password, --password-stdin, or ATHENA_SUPER_ADMIN_PASSWORD)")
	}

	props := config.LoadFromEnv()
	bundle, err := config.OpenDatabase(context.Background(), props.DatabaseURL)
	if err != nil {
		return err
	}
	defer bundle.Close()

	authSvc, _ := buildOpsServices(bundle, props)
	var namePtr *string
	if strings.TrimSpace(*displayName) != "" {
		n := strings.TrimSpace(*displayName)
		namePtr = &n
	}
	res, err := authSvc.BootstrapSuperAdmin(*email, pwd, namePtr)
	if err != nil {
		return err
	}
	action := "updated"
	if res.Created {
		action = "created"
	}
	fmt.Printf("super_admin %s: id=%s email=%s\n", action, res.User.ID, res.User.Email)
	return nil
}

// RunPromoteAdmin 对应 OpsCliRunner 中的 promote-admin 运维子命令。
func RunPromoteAdmin(args []string) error {
	fs := flag.NewFlagSet("promote-admin", flag.ContinueOnError)
	email := fs.String("email", "", "user email")
	userID := fs.String("user-id", "", "user id")
	if err := fs.Parse(args); err != nil {
		return err
	}
	props := config.LoadFromEnv()
	bundle, err := config.OpenDatabase(context.Background(), props.DatabaseURL)
	if err != nil {
		return err
	}
	defer bundle.Close()

	authSvc, _ := buildOpsServices(bundle, props)
	user, err := authSvc.PromoteAdmin(*email, *userID)
	if err != nil {
		return err
	}
	fmt.Printf("promoted super_admin: id=%s email=%s\n", user.ID, user.Email)
	return nil
}

// RunSyncFeishuOrg 对应 OpsCliRunner 中的 sync-feishu-org 运维子命令。
func RunSyncFeishuOrg(args []string) error {
	props := config.LoadFromEnv()
	bundle, err := config.OpenDatabase(context.Background(), props.DatabaseURL)
	if err != nil {
		return err
	}
	defer bundle.Close()

	_, orgSvc := buildOpsServices(bundle, props)
	summary, err := orgSvc.SyncFromFeishuSystem()
	if err != nil {
		return err
	}
	fmt.Printf("feishu_sync_ok: depts_upserted=%d depts_archived=%d users_upserted=%d users_disabled=%d sessions_revoked=%d\n",
		summary.DepartmentsUpserted, summary.DepartmentsArchived, summary.UsersUpserted, summary.UsersDisabled, summary.SessionsRevoked)
	return nil
}

type maintenanceCounters struct {
	Mode            string `json:"mode"`
	ExaminedCount   int    `json:"examined_count"`
	CandidateCount  int    `json:"candidate_count"`
	ReferencedCount int    `json:"referenced_count"`
	EligibleCount   int    `json:"eligible_count"`
	DeletedCount    int    `json:"deleted_count"`
	FailedCount     int    `json:"failed_count"`
}

// RunFileMaintenance 对应 OpsCliRunner.runFileMaintenance，停写窗口内扫描并回收未被数据库引用的孤儿对象。
func RunFileMaintenance(args []string) error {
	fs := flag.NewFlagSet("file-maintenance", flag.ContinueOnError)
	execute := fs.Bool("execute", false, "execute orphan cleanup")
	confirmStopped := fs.Bool("confirm-all-writers-stopped", false, "confirm all writers are stopped")
	retentionSeconds := fs.Int("retention-seconds", minRetentionSeconds, "minimum object age in seconds before deletion")
	pageSize := fs.Int("page-size", maxPageSize, "object listing page size (1..1000)")
	deleteBatchSize := fs.Int("delete-batch-size", maxDeleteBatchSize, "batch size for reference lookup and deletion (1..100)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *execute && !*confirmStopped {
		return errors.New("--confirm-all-writers-stopped is required when --execute is set")
	}
	if *retentionSeconds < minRetentionSeconds {
		return errors.New("file_maintenance_grace_period_invalid")
	}
	if *pageSize < 1 || *pageSize > maxPageSize {
		return errors.New("file_maintenance_page_size_invalid")
	}
	if *deleteBatchSize < 1 || *deleteBatchSize > maxDeleteBatchSize {
		return errors.New("file_maintenance_delete_batch_invalid")
	}

	ctx := context.Background()
	props := config.LoadFromEnv()
	bundle, err := config.OpenDatabase(ctx, props.DatabaseURL)
	if err != nil {
		return err
	}
	defer bundle.Close()

	objStorage := storage.NewObjectStorageService(props.Storage)
	sfRepository := filerepository.NewSessionFileRepository(bundle.Gorm)

	counters, err := executeFileMaintenance(ctx, objStorage, sfRepository, config.NowUTC(), *retentionSeconds, *pageSize, *deleteBatchSize, *execute)
	if err != nil {
		return err
	}
	outBytes, _ := json.Marshal(counters)
	fmt.Println(string(outBytes))
	if counters.FailedCount > 0 {
		return fmt.Errorf("file_maintenance_completed_with_failures: failed_count=%d", counters.FailedCount)
	}
	return nil
}

type maintenanceStorage interface {
	List(ctx context.Context, prefix, startAfter string, maxItems int) ([]storage.ObjectItem, error)
	Delete(ctx context.Context, key string) error
}

type maintenanceRefLookup interface {
	FindReferencedObjectKeys(keys []string) ([]string, error)
}

func executeFileMaintenance(
	ctx context.Context,
	objStorage maintenanceStorage,
	refLookup maintenanceRefLookup,
	now time.Time,
	retentionSeconds, pageSize, deleteBatchSize int,
	execute bool,
) (*maintenanceCounters, error) {
	mode := "dry-run"
	if execute {
		mode = "execute"
	}
	counters := &maintenanceCounters{Mode: mode}
	cutoff := now.Add(-time.Duration(retentionSeconds) * time.Second)

	pendingCandidates := make([]string, 0, deleteBatchSize)
	pendingDeletes := make([]string, 0, deleteBatchSize)

	processBatch := func() {
		if len(pendingCandidates) == 0 {
			return
		}
		found, err := refLookup.FindReferencedObjectKeys(pendingCandidates)
		if err != nil {
			log.Printf("file_maintenance_reference_query_failed count=%d err=%v", len(pendingCandidates), err)
			counters.FailedCount += len(pendingCandidates)
			pendingCandidates = pendingCandidates[:0]
			return
		}
		refSet := make(map[string]struct{}, len(found))
		for _, k := range found {
			refSet[k] = struct{}{}
		}
		for _, key := range pendingCandidates {
			if _, ok := refSet[key]; ok {
				counters.ReferencedCount++
				continue
			}
			counters.EligibleCount++
			if execute {
				pendingDeletes = append(pendingDeletes, key)
			}
		}
		pendingCandidates = pendingCandidates[:0]

		if !execute {
			return
		}
		for len(pendingDeletes) >= deleteBatchSize {
			batch := pendingDeletes[:deleteBatchSize]
			for _, key := range batch {
				if err := objStorage.Delete(ctx, key); err != nil {
					counters.FailedCount++
					log.Printf("file_maintenance_delete_failed key=%s err=%v", key, err)
				} else {
					counters.DeletedCount++
				}
			}
			pendingDeletes = pendingDeletes[deleteBatchSize:]
		}
	}

	for _, prefix := range fileObjectPrefixes {
		afterKey := ""
		for {
			items, err := objStorage.List(ctx, prefix, afterKey, pageSize)
			if err != nil {
				return counters, err
			}
			if len(items) == 0 {
				break
			}
			for _, item := range items {
				counters.ExaminedCount++
				if item.LastModified == nil || item.LastModified.After(cutoff) {
					continue
				}
				counters.CandidateCount++
				pendingCandidates = append(pendingCandidates, item.ObjectKey)
				if len(pendingCandidates) >= deleteBatchSize {
					processBatch()
				}
			}
			afterKey = items[len(items)-1].ObjectKey
			if len(items) < pageSize {
				break
			}
		}
	}

	processBatch()
	if execute && len(pendingDeletes) > 0 {
		for _, key := range pendingDeletes {
			if err := objStorage.Delete(ctx, key); err != nil {
				counters.FailedCount++
				log.Printf("file_maintenance_delete_failed key=%s err=%v", key, err)
			} else {
				counters.DeletedCount++
			}
		}
	}
	return counters, nil
}

func buildOpsServices(bundle *config.DBBundle, props *config.AthenaProperties) (*authservice.AuthService, *orgservice.OrgService) {
	um := orgrepository.NewUserRepository(bundle.Gorm)
	dm := orgrepository.NewDepartmentRepository(bundle.Gorm)
	udm := orgrepository.NewUserDepartmentRepository(bundle.Gorm)
	dsm := orgrepository.NewDeptAdminScopeRepository(bundle.Gorm)
	asm := authrepository.NewAuthSessionRepository(bundle.Gorm)
	fc := orgclient.NewFeishuClient(props.Feishu)

	orgSvc := orgservice.NewOrgService(bundle.Gorm, um, dm, udm, dsm, asm, fc)
	authSvc := authservice.NewAuthService(
		bundle.Gorm, um, asm, orgSvc, fc,
		authservice.NewOAuthStateStore(nil, props.IsProduction()),
		authservice.NewLoginRateLimiter(nil, props.IsProduction()),
		crypto.NewArgon2PasswordHasher(),
		props,
	)
	return authSvc, orgSvc
}
