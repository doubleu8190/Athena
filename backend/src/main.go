package main

import (
	"athena-golang/src/security/filter"
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"

	"athena-golang/src/access/service"
	authapi "athena-golang/src/auth/api"
	"athena-golang/src/auth/service"
	"athena-golang/src/cli"
	"athena-golang/src/config"

	"athena-golang/src/file/service"
	"athena-golang/src/knowledge/client"
	"athena-golang/src/knowledge/pipeline"
	"athena-golang/src/knowledge/service"
	knowledgeworker "athena-golang/src/knowledge/worker"
	"athena-golang/src/llm/client"
	"athena-golang/src/llm/service"
	"athena-golang/src/mcp/client"
	"athena-golang/src/message/service"
	"athena-golang/src/org/client"
	"athena-golang/src/org/service"
	"athena-golang/src/preference/service"
	"athena-golang/src/project/service"
	"athena-golang/src/run/service"
	"athena-golang/src/run/worker"
	"athena-golang/src/security/crypto"
	"athena-golang/src/session/service"
	"athena-golang/src/skill/service"
	"athena-golang/src/storage"
	"athena-golang/src/subagent/service"
	"athena-golang/src/systemprompt/service"
	"athena-golang/src/tool/service"
)

func main() {
	cmd := "api"
	var args []string
	if len(os.Args) > 1 {
		cmd = os.Args[1]
		args = os.Args[2:]
	}

	switch cmd {
	case "api":
		if err := runAPI(); err != nil {
			log.Fatalf("api exit: %v", err)
		}
	case "migrate":
		if err := runMigrate(); err != nil {
			log.Fatalf("migrate failed: %v", err)
		}
	case "bootstrap-super-admin":
		if err := cli.RunBootstrapSuperAdmin(args); err != nil {
			log.Fatalf("bootstrap-super-admin failed: %v", err)
		}
	case "promote-admin":
		if err := cli.RunPromoteAdmin(args); err != nil {
			log.Fatalf("promote-admin failed: %v", err)
		}
	case "sync-feishu-org":
		if err := cli.RunSyncFeishuOrg(args); err != nil {
			log.Fatalf("sync-feishu-org failed: %v", err)
		}
	case "file-maintenance":
		if err := cli.RunFileMaintenance(args); err != nil {
			log.Fatalf("file-maintenance failed: %v", err)
		}
	case "knowledge-worker":
		if err := runKnowledgeWorker(); err != nil {
			log.Fatalf("knowledge-worker exit: %v", err)
		}
	case "worker":
		if err := runRunWorker(); err != nil {
			log.Fatalf("worker exit: %v", err)
		}
	default:
		fmt.Fprintf(os.Stderr, "unknown subcommand: %s\n", cmd)
		os.Exit(2)
	}
}

func runAPI() error {
	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return fmt.Errorf("load config: %w", err)
	}
	if err := cfg.ValidateProductionGuardrails(); err != nil {
		return fmt.Errorf("production guardrails: %w", err)
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer dbBundle.Close()

	redisClient, err := config.NewRedisClient(ctx, cfg.Redis.URL)
	if err != nil {
		return fmt.Errorf("open redis: %w", err)
	}
	if redisClient != nil {
		defer redisClient.Close()
	}

	var storageClient *storage.Client
	if cfg.Storage != nil {
		storageClient, err = storage.NewClient(cfg.Storage)
		if err != nil {
			return fmt.Errorf("open storage: %w", err)
		}
	}

	cipher, err := security.NewSecretCipherFromEnv()
	if err != nil {
		log.Printf("warning: SecretCipher not configured (%v); LLM/MCP secret operations will fail until ATHENA_MCP_SECRET_KEY is set", err)
	}

	var limiter auth.RateLimiter
	var stateStore auth.OAuthStateStore
	if redisClient != nil {
		limiter = auth.NewRedisFixedWindowRateLimiter(redisClient, 10, time.Minute)
		stateStore = auth.NewRedisOAuthStateStore(redisClient, 5*time.Minute)
	} else {
		limiter = auth.NewMemoryFixedWindowRateLimiter(10, time.Minute)
		stateStore = auth.NewMemoryOAuthStateStore(5 * time.Minute)
	}

	var feishuClient *feishu.Client
	if cfg.Auth.FeishuEnabled {
		feishuClient = feishu.NewClient(cfg.Feishu.AppID, cfg.Feishu.AppSecret, cfg.Feishu.RedirectURI, cfg.Feishu.BaseURL)
	}

	if !cfg.Production && cfg.Auth.MockEnabled {
		if err := org.SeedMockOrganization(ctx, dbBundle.Gorm); err != nil {
			return fmt.Errorf("seed mock organization: %w", err)
		}
	}

	authSvc := auth.NewAuthService(
		dbBundle.Gorm,
		security.NewArgon2PasswordHasher(),
		limiter,
		stateStore,
		feishuClient,
		cfg.Auth.FeishuEnabled,
		cfg.Auth.MockEnabled,
	)
	orgSvc := org.NewOrgService(dbBundle.Gorm, feishuClient, cfg.Auth.FeishuEnabled)
	promptSvc := systemprompt.NewSystemPromptService(dbBundle.Gorm)
	prefSvc := preference.NewPreferenceService(dbBundle.Gorm)
	llmSvc := llm.NewModelProfileService(dbBundle.Gorm, cipher)
	projSvc := project.NewProjectService(dbBundle.Gorm)
	sessSvc := session.NewSessionService(dbBundle.Gorm)
	msgSvc := message.NewMessageService(dbBundle.Gorm)
	fileSvc := file.NewSessionFileService(dbBundle.Gorm, storageClient)
	accessSvc := access.NewAccessPolicyService(dbBundle.Gorm)
	mcpCli := mcp.NewClient(cfg.MCP.StdioBaseEnvNames)
	toolMgr := tool.NewToolManager(dbBundle.Gorm, cipher, accessSvc, mcpCli)
	skillSvc := skill.NewSkillService(dbBundle.Gorm, storageClient, accessSvc)
	subagentSvc := subagent.NewSubagentService(dbBundle.Gorm, accessSvc)

	var embClient *embedding.Client
	if cfg.Embedding.BaseURL != "" {
		embClient, err = embedding.NewClient(embedding.Config{
			BaseURL:        cfg.Embedding.BaseURL,
			APIKey:         cfg.Embedding.APIKey,
			Model:          cfg.Embedding.Model,
			Dimensions:     cfg.Embedding.Dimensions,
			SendDimensions: cfg.Embedding.SendDimensions,
			TimeoutSeconds: cfg.Embedding.TimeoutSeconds,
			BatchSize:      cfg.Embedding.BatchSize,
		})
		if err != nil {
			return fmt.Errorf("init embedding client: %w", err)
		}
	}
	profileID, _ := embedding.RemoteEmbeddingProfileID(cfg.Embedding.Model, cfg.Embedding.Dimensions)
	tokenizer := parser.NewChineseTokenizer()
	knowledgeSvc := knowledge.NewKnowledgeService(dbBundle.Gorm, storageClient, accessSvc, embClient, tokenizer, cfg.Knowledge.SemanticMinScore, profileID)
	knowledgeSvc.ConfigureRerank(cfg.Rerank)
	projKBSvc := knowledge.NewProjectKnowledgeService(dbBundle.Gorm, knowledgeSvc)
	runSvc := run.NewRunService(dbBundle.Gorm)
	runStreamSvc := run.NewRunStreamService(runSvc, authSvc, redisClient)

	if cfg.Production {
		gin.SetMode(gin.ReleaseMode)
	}
	router := NewRouterWithDeps(RouterDeps{
		AuthService:             authSvc,
		OrgService:              orgSvc,
		SystemPromptService:     promptSvc,
		PreferenceService:       prefSvc,
		LLMService:              llmSvc,
		ProjectService:          projSvc,
		SessionService:          sessSvc,
		MessageService:          msgSvc,
		SessionFileService:      fileSvc,
		ToolManager:             toolMgr,
		SkillService:            skillSvc,
		SubagentService:         subagentSvc,
		KnowledgeService:        knowledgeSvc,
		ProjectKnowledgeService: projKBSvc,
		RunService:              runSvc,
		RunStreamService:        runStreamSvc,
		CookieConfig: authapi.AuthCookieConfig{
			Name:   filter.DefaultCookieName,
			Secure: cfg.Auth.CookieSecure,
		},
		PublicOrigin: cfg.Auth.PublicOrigin,
	})

	srv := &http.Server{
		Addr:              cfg.HTTPAddr,
		Handler:           router,
		ReadHeaderTimeout: 10 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		log.Printf("athena-api listening on %s (env=%s)", cfg.HTTPAddr, cfg.Env)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	select {
	case err := <-errCh:
		return err
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return srv.Shutdown(shutdownCtx)
	}
}

func runMigrate() error {
	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return fmt.Errorf("load config: %w", err)
	}
	return config.RunMigrations(cfg.Database.URL)
}

func runKnowledgeWorker() error {
	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return fmt.Errorf("load config: %w", err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer dbBundle.Close()

	var storageClient *storage.Client
	if cfg.Storage != nil {
		storageClient, err = storage.NewClient(cfg.Storage)
		if err != nil {
			return fmt.Errorf("open storage: %w", err)
		}
	}

	var embClient *embedding.Client
	if cfg.Embedding.BaseURL != "" {
		embClient, err = embedding.NewClient(embedding.Config{
			BaseURL:        cfg.Embedding.BaseURL,
			APIKey:         cfg.Embedding.APIKey,
			Model:          cfg.Embedding.Model,
			Dimensions:     cfg.Embedding.Dimensions,
			SendDimensions: cfg.Embedding.SendDimensions,
			TimeoutSeconds: cfg.Embedding.TimeoutSeconds,
			BatchSize:      cfg.Embedding.BatchSize,
		})
		if err != nil {
			return fmt.Errorf("init embedding client: %w", err)
		}
	}

	kw := knowledgeworker.NewKnowledgeWorker(
		dbBundle.Gorm,
		storageClient,
		parser.NewDocumentExtractor(nil),
		parser.NewChineseTokenizer(),
		embClient,
		cfg.Knowledge.OwnerConcurrency,
	)
	log.Printf("athena-knowledge-worker started (concurrency=%d)", cfg.Knowledge.WorkerConcurrency)
	kw.Run(ctx, cfg.Knowledge.WorkerConcurrency)
	return nil
}

func runRunWorker() error {
	cfg, err := config.LoadFromEnv(nil)
	if err != nil {
		return fmt.Errorf("load config: %w", err)
	}
	if err := cfg.ValidateProductionGuardrails(); err != nil {
		return fmt.Errorf("production guardrails: %w", err)
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.Open(ctx, cfg.Database)
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer dbBundle.Close()

	redisClient, err := config.NewRedisClient(ctx, cfg.Redis.URL)
	if err != nil {
		return fmt.Errorf("open redis: %w", err)
	}
	if redisClient != nil {
		defer redisClient.Close()
	}

	var storageClient *storage.Client
	if cfg.Storage != nil {
		storageClient, err = storage.NewClient(cfg.Storage)
		if err != nil {
			return fmt.Errorf("open storage: %w", err)
		}
	}

	cipher, err := security.NewSecretCipherFromEnv()
	if err != nil {
		return fmt.Errorf("init secret cipher: %w", err)
	}

	var embClient *embedding.Client
	if cfg.Embedding.BaseURL != "" {
		embClient, err = embedding.NewClient(embedding.Config{
			BaseURL:        cfg.Embedding.BaseURL,
			APIKey:         cfg.Embedding.APIKey,
			Model:          cfg.Embedding.Model,
			Dimensions:     cfg.Embedding.Dimensions,
			SendDimensions: cfg.Embedding.SendDimensions,
			TimeoutSeconds: cfg.Embedding.TimeoutSeconds,
			BatchSize:      cfg.Embedding.BatchSize,
		})
		if err != nil {
			return fmt.Errorf("init embedding client: %w", err)
		}
	}

	accessSvc := access.NewAccessPolicyService(dbBundle.Gorm)
	prefSvc := preference.NewPreferenceService(dbBundle.Gorm)
	profileID, _ := embedding.RemoteEmbeddingProfileID(cfg.Embedding.Model, cfg.Embedding.Dimensions)
	knowledgeSvc := knowledge.NewKnowledgeService(dbBundle.Gorm, storageClient, accessSvc, embClient, parser.NewChineseTokenizer(), cfg.Knowledge.SemanticMinScore, profileID)
	knowledgeSvc.ConfigureRerank(cfg.Rerank)
	mcpCli := mcp.NewClient(cfg.MCP.StdioBaseEnvNames)
	toolMgr := tool.NewToolManager(dbBundle.Gorm, cipher, accessSvc, mcpCli)
	runSvc := run.NewRunService(dbBundle.Gorm)
	runStreamSvc := run.NewRunStreamService(runSvc, nil, redisClient)

	rw := worker.NewRunWorker(
		dbBundle.Gorm,
		cipher,
		accessSvc,
		prefSvc,
		knowledgeSvc,
		toolMgr,
		mcpCli,
		llmclient.NewClient(nil),
		runStreamSvc,
		cfg.RunWorker,
		storageClient,
	)
	if err := rw.ConfigureSandbox(cfg.Sandbox, file.NewSessionFileService(dbBundle.Gorm, storageClient)); err != nil {
		return fmt.Errorf("configure sandbox: %w", err)
	}
	log.Printf("athena-run-worker started (concurrency=%d)", cfg.RunWorker.Concurrency)
	rw.Run(ctx)
	return nil
}
