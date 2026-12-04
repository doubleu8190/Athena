package cli

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"

	"athena-golang/src/auth/service"
	"athena-golang/src/config"

	"athena-golang/src/org/client"
	"athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
)

// RunBootstrapSuperAdmin 对应 Athena_v2 cli.bootstrap_super_admin。
func RunBootstrapSuperAdmin(args []string) error {
	fs := flag.NewFlagSet("bootstrap-super-admin", flag.ContinueOnError)
	email := fs.String("email", "", "super admin email")
	passwordStdin := fs.Bool("password-stdin", false, "read password from stdin")
	displayName := fs.String("display-name", "", "display name")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if strings.TrimSpace(*email) == "" {
		return fmt.Errorf("--email is required")
	}
	var password string
	if *passwordStdin {
		reader := bufio.NewReader(os.Stdin)
		line, err := reader.ReadString('\n')
		if err != nil && err != io.EOF {
			return err
		}
		password = strings.TrimRight(line, "\r\n")
	}
	if password == "" {
		return fmt.Errorf("--password-stdin with non-empty password is required")
	}

	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return err
	}
	ctx := context.Background()
	bundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return err
	}
	defer bundle.Close()

	authSvc := auth.NewAuthService(bundle.Gorm, security.NewArgon2PasswordHasher(), nil, nil, nil, false, false)
	user, err := authSvc.BootstrapSuperAdmin(ctx, *email, password, *displayName)
	if err != nil {
		return err
	}
	fmt.Printf("super_admin ready: id=%s email=%s\n", user.ID, *email)
	return nil
}

// RunPromoteAdmin 对应 Athena_v2 cli.promote_admin。
func RunPromoteAdmin(args []string) error {
	fs := flag.NewFlagSet("promote-admin", flag.ContinueOnError)
	email := fs.String("email", "", "user email to promote")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if strings.TrimSpace(*email) == "" {
		return fmt.Errorf("--email is required")
	}

	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return err
	}
	ctx := context.Background()
	bundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return err
	}
	defer bundle.Close()

	authSvc := auth.NewAuthService(bundle.Gorm, security.NewArgon2PasswordHasher(), nil, nil, nil, false, false)
	user, err := authSvc.PromoteAdmin(ctx, *email)
	if err != nil {
		return err
	}
	fmt.Printf("promoted to super_admin: id=%s email=%s\n", user.ID, *email)
	return nil
}

// RunSyncFeishuOrg 对应 Athena_v2 cli.sync_feishu_org。
func RunSyncFeishuOrg(args []string) error {
	_ = args
	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return err
	}
	ctx := context.Background()
	bundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return err
	}
	defer bundle.Close()

	var feishuClient *feishu.Client
	if cfg.Auth.FeishuEnabled {
		feishuClient = feishu.NewClient(cfg.Feishu.AppID, cfg.Feishu.AppSecret, cfg.Feishu.RedirectURI, cfg.Feishu.BaseURL)
	}
	orgSvc := org.NewOrgService(bundle.Gorm, feishuClient, cfg.Auth.FeishuEnabled)
	summary, err := orgSvc.SyncFeishuOrg(ctx, nil)
	if err != nil {
		return err
	}
	fmt.Printf("feishu sync done: depts_upserted=%d depts_archived=%d users_upserted=%d users_disabled=%d sessions_revoked=%d\n",
		summary.DepartmentsUpserted, summary.DepartmentsArchived, summary.UsersUpserted, summary.UsersDisabled, summary.SessionsRevoked)
	return nil
}
