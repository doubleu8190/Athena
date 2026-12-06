package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	accrepository "athena-golang/src/access/repository"
	accservice "athena-golang/src/access/service"
	authctl "athena-golang/src/auth/api"
	authrepository "athena-golang/src/auth/repository"
	authservice "athena-golang/src/auth/service"
	"athena-golang/src/cli"
	"athena-golang/src/config"
	filectl "athena-golang/src/file/api"
	filerepository "athena-golang/src/file/repository"
	fileservice "athena-golang/src/file/service"
	kbclient "athena-golang/src/knowledge/client"
	kbctl "athena-golang/src/knowledge/api"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	kbworker "athena-golang/src/knowledge/worker"
	llmclient "athena-golang/src/llm/client"
	llmctl "athena-golang/src/llm/api"
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	mcpclient "athena-golang/src/mcp/client"
	mcpctl "athena-golang/src/mcp/api"
	mcprepository "athena-golang/src/mcp/repository"
	mcpservice "athena-golang/src/mcp/service"
	msgctl "athena-golang/src/message/api"
	msgrepository "athena-golang/src/message/repository"
	msgservice "athena-golang/src/message/service"
	orgclient "athena-golang/src/org/client"
	orgctl "athena-golang/src/org/api"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	prefctl "athena-golang/src/preference/api"
	prefrepository "athena-golang/src/preference/repository"
	prefservice "athena-golang/src/preference/service"
	projctl "athena-golang/src/project/api"
	projrepository "athena-golang/src/project/repository"
	projservice "athena-golang/src/project/service"
	runctl "athena-golang/src/run/api"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	runworker "athena-golang/src/run/worker"
	"athena-golang/src/sandbox"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	sessctl "athena-golang/src/session/api"
	sessrepository "athena-golang/src/session/repository"
	sessservice "athena-golang/src/session/service"
	skillctl "athena-golang/src/skill/api"
	skillrepository "athena-golang/src/skill/repository"
	skillrt "athena-golang/src/skill/runtime"
	skillservice "athena-golang/src/skill/service"
	"athena-golang/src/storage"
	subctl "athena-golang/src/subagent/api"
	subrepository "athena-golang/src/subagent/repository"
	subservice "athena-golang/src/subagent/service"
	spctl "athena-golang/src/systemprompt/api"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"
	toolctl "athena-golang/src/tool/api"
	toolrt "athena-golang/src/tool/runtime"
	toolservice "athena-golang/src/tool/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
	"github.com/redis/go-redis/v9"
)

func main() {
	cmd := "api"
	var args []string
	if len(os.Args) > 1 {
		cmd = os.Args[1]
		args = os.Args[2:]
	}

	var err error
	switch cmd {
	case "api":
		err = runAPI()
	case "migrate":
		err = runMigrate()
	case "worker":
		err = runWorker()
	case "knowledge-worker":
		err = runKnowledgeWorker()
	case "bootstrap-super-admin":
		err = cli.RunBootstrapSuperAdmin(args)
	case "promote-admin":
		err = cli.RunPromoteAdmin(args)
	case "sync-feishu-org":
		err = cli.RunSyncFeishuOrg(args)
	case "file-maintenance":
		err = cli.RunFileMaintenance(args)
	default:
		fmt.Fprintf(os.Stderr, "unknown subcommand: %s\n", cmd)
		os.Exit(2)
	}
	if err != nil {
		log.Fatalf("%s exit: %v", cmd, err)
	}
}

func runMigrate() error {
	props := config.LoadFromEnv()
	return config.RunMigrations(props.DatabaseURL)
}

func runAPI() error {
	props := config.LoadFromEnv()
	if err := config.ValidateGuardrails(props); err != nil {
		return fmt.Errorf("guardrails: %w", err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.OpenDatabase(ctx, props.DatabaseURL)
	if err != nil {
		return err
	}
	defer dbBundle.Close()

	redisClient, err := config.NewRedisClient(ctx, props.Redis.URL)
	if err != nil {
		return err
	}
	if redisClient != nil {
		defer redisClient.Close()
	}

	if !props.IsProduction() && props.AuthMockEnabled {
		if err := orgservice.SeedMockOrganization(dbBundle.Gorm); err != nil {
			return fmt.Errorf("seed mock org: %w", err)
		}
	}

	router := buildRouter(dbBundle, redisClient, props)
	srv := &http.Server{
		Addr:              props.HTTPAddr,
		Handler:           router,
		ReadHeaderTimeout: 10 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		log.Printf("athena-api listening on %s (env=%s)", props.HTTPAddr, props.Env)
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

func runKnowledgeWorker() error {
	props := config.LoadFromEnv()
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.OpenDatabase(ctx, props.DatabaseURL)
	if err != nil {
		return err
	}
	defer dbBundle.Close()

	objStorage := storage.NewObjectStorageService(props.Storage)
	embClient := kbclient.NewRemoteEmbeddingClient(props.Embedding)
	var docParser *kbpipe.DocumentParserService
	if ocrClient := kbclient.NewRemoteOCRClient(props.OCR); ocrClient.IsConfigured() {
		docParser = kbpipe.NewDocumentParserServiceWithOCRConfig(ocrClient, props.OCR.MinTextChars)
	} else {
		docParser = kbpipe.NewDocumentParserService()
	}
	kw := kbworker.NewKnowledgeWorkerScheduler(
		kbrepository.NewKnowledgeJobRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeDocumentVersionRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeDocumentRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeSourceRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeChunkRepository(dbBundle.Gorm),
		objStorage,
		docParser,
		kbpipe.NewTokenTextChunker(llmclient.NewTokenCounter().CountTokensDefault),
		kbpipe.NewChineseTokenizer(),
		embClient,
	)
	log.Printf("athena-knowledge-worker started (concurrency=%d)", props.Workers.Knowledge.WorkerConcurrency)
	kw.Run(ctx, props.Workers.Knowledge.WorkerConcurrency)
	return nil
}

func runWorker() error {
	props := config.LoadFromEnv()
	if err := config.ValidateGuardrails(props); err != nil {
		return fmt.Errorf("guardrails: %w", err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	dbBundle, err := config.OpenDatabase(ctx, props.DatabaseURL)
	if err != nil {
		return err
	}
	defer dbBundle.Close()

	redisClient, err := config.NewRedisClient(ctx, props.Redis.URL)
	if err != nil {
		return err
	}
	if redisClient != nil {
		defer redisClient.Close()
	}

	cipher, err := initSecretCipher(props)
	if err != nil {
		log.Printf("warning: secret cipher not configured: %v", err)
	}

	objStorage := storage.NewObjectStorageService(props.Storage)
	um := orgrepository.NewUserRepository(dbBundle.Gorm)
	dm := orgrepository.NewDepartmentRepository(dbBundle.Gorm)
	udm := orgrepository.NewUserDepartmentRepository(dbBundle.Gorm)
	dsm := orgrepository.NewDeptAdminScopeRepository(dbBundle.Gorm)
	asm := authrepository.NewAuthSessionRepository(dbBundle.Gorm)
	gm := accrepository.NewResourceVisibilityGrantRepository(dbBundle.Gorm)

	accessSvc := accservice.NewAccessPolicyService(dbBundle.Gorm, um, dm, udm, dsm, gm)
	prefSvc := prefservice.NewPreferenceService(dbBundle.Gorm, prefrepository.NewUserWorkProfileRepository(dbBundle.Gorm), prefrepository.NewUserMemoryRepository(dbBundle.Gorm), um)
	spSvc := spservice.NewSystemPromptService(dbBundle.Gorm, sprepository.NewSystemPromptVersionRepository(dbBundle.Gorm), sprepository.NewSystemPromptSettingRepository(dbBundle.Gorm), asm, um)
	llmSvc := llmservice.NewModelProfileService(
		dbBundle.Gorm,
		llmrepository.NewLlmModelProfileVersionRepository(dbBundle.Gorm),
		llmrepository.NewLlmDefaultModelProfileRepository(dbBundle.Gorm),
		llmrepository.NewLlmCompressionPolicyVersionRepository(dbBundle.Gorm),
		llmrepository.NewLlmCurrentCompressionPolicyRepository(dbBundle.Gorm),
		asm, um, cipher,
	)

	sessRepository := sessrepository.NewSessionRepository(dbBundle.Gorm)
	projRepository := projrepository.NewProjectRepository(dbBundle.Gorm)
	fileSvc := fileservice.NewSessionFileService(dbBundle.Gorm, filerepository.NewSessionFileRepository(dbBundle.Gorm), sessRepository, objStorage)
	mcpTransport := mcpclient.NewMcpTransportClient(props.MCP)
	mcpSrvRepository := mcprepository.NewMcpServerRepository(dbBundle.Gorm)
	mcpToolRepository := mcprepository.NewMcpToolRepository(dbBundle.Gorm)
	mcpSvc := mcpservice.NewMcpService(dbBundle.Gorm, mcpSrvRepository, mcpToolRepository, accessSvc, mcpTransport, cipher)

	kbBaseRepository := kbrepository.NewKnowledgeBaseRepository(dbBundle.Gorm)
	kbSearchSvc := kbservice.NewKnowledgeSearchService(
		kbBaseRepository,
		kbrepository.NewKnowledgeChunkRepository(dbBundle.Gorm),
		accessSvc,
		kbclient.NewRemoteEmbeddingClient(props.Embedding),
		kbclient.NewRemoteRerankClient(props.Rerank),
		kbpipe.NewChineseTokenizer(),
		props.Workers.Knowledge.SemanticMinScore,
		props.Rerank,
	)

	sbClient := sandbox.NewDelegatingSandboxExecutionClient(props)
	sbWorkspace := sandbox.NewSandboxWorkspaceService(fileSvc, props)
	sbToolExec := sandbox.NewSandboxToolExecutor(sbClient, sbWorkspace, props)

	skillExecRepository := skillrepository.NewSkillExecutionRepository(dbBundle.Gorm)
	skillSvc := skillservice.NewSkillService(dbBundle.Gorm, skillrepository.NewSkillRepository(dbBundle.Gorm), skillrepository.NewSkillVersionRepository(dbBundle.Gorm), skillExecRepository, accessSvc, objStorage)
	skillScriptExec := skillrt.NewSkillScriptExecutor(skillExecRepository, objStorage, sbToolExec.ExecuteSkillPackage)

	toolBridge := toolrt.NewAthenaToolExecutionBridge(
		props, um, mcpSrvRepository, mcpToolRepository, accessSvc, mcpSvc, mcpTransport,
		kbSearchSvc, fileSvc, prefSvc, skillSvc, skillScriptExec, sbToolExec, objStorage,
	)

	runRepository := runrepository.NewRunRepository(dbBundle.Gorm)
	toolCallRepository := runrepository.NewRunToolCallRepository(dbBundle.Gorm)
	inputReqRepository := runrepository.NewRunInputRequestRepository(dbBundle.Gorm)
	summaryRepository := runrepository.NewSessionContextSummaryRepository(dbBundle.Gorm)
	eventRepository := runrepository.NewRunEventRepository(dbBundle.Gorm)
	eventPub := runservice.NewRunEventPublisher(dbBundle.Gorm, runRepository, eventRepository, redisClient)
	reasoningSvc := runservice.NewRunReasoningService(runRepository, runrepository.NewRunReasoningRepository(dbBundle.Gorm))
	llmClient := llmclient.NewOpenAIStreamingClient(nil)
	autoTitleSvc := runservice.NewAutoTitleService(sessRepository, llmSvc, llmClient)
	convMsgRepository := msgrepository.NewConversationMessageRepository(dbBundle.Gorm)
	execMsgWriter := msgservice.NewExecutionMessageWriter(dbBundle.Gorm, msgrepository.NewExecutionMessageRepository(dbBundle.Gorm))
	subagentSvc := subservice.NewSubagentService(dbBundle.Gorm, subrepository.NewSubagentRepository(dbBundle.Gorm), mcpSrvRepository, mcpToolRepository, llmrepository.NewLlmModelProfileVersionRepository(dbBundle.Gorm), accessSvc)

	contextAssembler := runworker.NewRunContextAssembler(
		sessRepository, projRepository, convMsgRepository, execMsgWriter, summaryRepository,
		um, dm, udm, kbBaseRepository, skillSvc, fileSvc, llmSvc, spSvc, prefSvc, llmClient, eventPub,
	)
	subagentCoordinator := runworker.NewSubagentRunCoordinator(
		dbBundle.Gorm, runRepository, toolCallRepository, execMsgWriter, subagentSvc, llmSvc, eventPub,
	)

	rw := runworker.NewRunWorkerScheduler(
		props,
		runRepository,
		toolCallRepository,
		inputReqRepository,
		sessRepository,
		convMsgRepository,
		execMsgWriter,
		llmSvc,
		llmClient,
		toolBridge,
		eventPub,
		reasoningSvc,
		autoTitleSvc,
		contextAssembler,
		subagentCoordinator,
	)
	log.Printf("athena-run-worker started (concurrency=%d)", props.Workers.Run.WorkerConcurrency)
	rw.Run(ctx)
	return nil
}

func buildRouter(dbBundle *config.DBBundle, redisClient *redis.Client, props *config.AthenaProperties) *gin.Engine {
	if props.IsProduction() {
		gin.SetMode(gin.ReleaseMode)
	}
	cipher, err := initSecretCipher(props)
	if err != nil {
		log.Printf("warning: secret cipher not configured: %v", err)
	}
	objStorage := storage.NewObjectStorageService(props.Storage)

	// Repositories
	um := orgrepository.NewUserRepository(dbBundle.Gorm)
	dm := orgrepository.NewDepartmentRepository(dbBundle.Gorm)
	udm := orgrepository.NewUserDepartmentRepository(dbBundle.Gorm)
	dsm := orgrepository.NewDeptAdminScopeRepository(dbBundle.Gorm)
	asm := authrepository.NewAuthSessionRepository(dbBundle.Gorm)
	gm := accrepository.NewResourceVisibilityGrantRepository(dbBundle.Gorm)
	projRepository := projrepository.NewProjectRepository(dbBundle.Gorm)
	sessRepository := sessrepository.NewSessionRepository(dbBundle.Gorm)
	convMsgRepository := msgrepository.NewConversationMessageRepository(dbBundle.Gorm)
	mcpSrvRepository := mcprepository.NewMcpServerRepository(dbBundle.Gorm)
	mcpToolRepository := mcprepository.NewMcpToolRepository(dbBundle.Gorm)
	llmProfRepository := llmrepository.NewLlmModelProfileVersionRepository(dbBundle.Gorm)
	kbBaseRepository := kbrepository.NewKnowledgeBaseRepository(dbBundle.Gorm)
	runRepository := runrepository.NewRunRepository(dbBundle.Gorm)
	runEventRepository := runrepository.NewRunEventRepository(dbBundle.Gorm)
	runTCRepository := runrepository.NewRunToolCallRepository(dbBundle.Gorm)

	// Services
	feishuCli := orgclient.NewFeishuClient(props.Feishu)
	orgSvc := orgservice.NewOrgService(dbBundle.Gorm, um, dm, udm, dsm, asm, feishuCli)
	authSvc := authservice.NewAuthService(
		dbBundle.Gorm, um, asm, orgSvc, feishuCli,
		authservice.NewOAuthStateStore(redisClient, props.IsProduction()),
		authservice.NewLoginRateLimiter(redisClient, props.IsProduction()),
		crypto.NewArgon2PasswordHasher(),
		props,
	)
	accessSvc := accservice.NewAccessPolicyService(dbBundle.Gorm, um, dm, udm, dsm, gm)
	spSvc := spservice.NewSystemPromptService(dbBundle.Gorm, sprepository.NewSystemPromptVersionRepository(dbBundle.Gorm), sprepository.NewSystemPromptSettingRepository(dbBundle.Gorm), asm, um)
	prefSvc := prefservice.NewPreferenceService(dbBundle.Gorm, prefrepository.NewUserWorkProfileRepository(dbBundle.Gorm), prefrepository.NewUserMemoryRepository(dbBundle.Gorm), um)
	llmSvc := llmservice.NewModelProfileService(
		dbBundle.Gorm, llmProfRepository,
		llmrepository.NewLlmDefaultModelProfileRepository(dbBundle.Gorm),
		llmrepository.NewLlmCompressionPolicyVersionRepository(dbBundle.Gorm),
		llmrepository.NewLlmCurrentCompressionPolicyRepository(dbBundle.Gorm),
		asm, um, cipher,
	)
	projSvc := projservice.NewProjectService(dbBundle.Gorm, projRepository, sessRepository)
	sessSvc := sessservice.NewSessionService(dbBundle.Gorm, sessRepository, projRepository)
	msgSvc := msgservice.NewMessageService(convMsgRepository, sessRepository)
	fileSvc := fileservice.NewSessionFileService(dbBundle.Gorm, filerepository.NewSessionFileRepository(dbBundle.Gorm), sessRepository, objStorage)
	mcpSvc := mcpservice.NewMcpService(dbBundle.Gorm, mcpSrvRepository, mcpToolRepository, accessSvc, mcpclient.NewMcpTransportClient(props.MCP), cipher)
	subSvc := subservice.NewSubagentService(dbBundle.Gorm, subrepository.NewSubagentRepository(dbBundle.Gorm), mcpSrvRepository, mcpToolRepository, llmProfRepository, accessSvc)
	skillM := skillrepository.NewSkillRepository(dbBundle.Gorm)
	skillVM := skillrepository.NewSkillVersionRepository(dbBundle.Gorm)
	skillSvc := skillservice.NewSkillService(dbBundle.Gorm, skillM, skillVM, skillrepository.NewSkillExecutionRepository(dbBundle.Gorm), accessSvc, objStorage)
	personalSkillSvc := skillservice.NewPersonalSkillService(dbBundle.Gorm, skillM, skillVM)
	kbSvc := kbservice.NewKnowledgeService(dbBundle.Gorm, kbBaseRepository, kbrepository.NewProjectKnowledgeBaseRepository(dbBundle.Gorm), projRepository, accessSvc)
	kbDocSvc := kbservice.NewKnowledgeDocumentService(
		dbBundle.Gorm, kbBaseRepository, kbrepository.NewKnowledgeDocumentRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeDocumentVersionRepository(dbBundle.Gorm), kbrepository.NewKnowledgeSourceRepository(dbBundle.Gorm),
		kbrepository.NewKnowledgeJobRepository(dbBundle.Gorm), kbrepository.NewKnowledgeRequestRepository(dbBundle.Gorm),
		accessSvc, objStorage,
	)
	kbSearchSvc := kbservice.NewKnowledgeSearchService(
		kbBaseRepository, kbrepository.NewKnowledgeChunkRepository(dbBundle.Gorm), accessSvc,
		kbclient.NewRemoteEmbeddingClient(props.Embedding), kbclient.NewRemoteRerankClient(props.Rerank),
		kbpipe.NewChineseTokenizer(), props.Workers.Knowledge.SemanticMinScore, props.Rerank,
	)
	toolGovSvc := toolservice.NewToolGovernanceService(dbBundle.Gorm, mcpSrvRepository, mcpToolRepository, accessSvc)
	eventPub := runservice.NewRunEventPublisher(dbBundle.Gorm, runRepository, runEventRepository, redisClient)
	reasoningSvc := runservice.NewRunReasoningService(runRepository, runrepository.NewRunReasoningRepository(dbBundle.Gorm))
	runSvc := runservice.NewRunService(
		dbBundle.Gorm, runRepository, runEventRepository, runTCRepository,
		runrepository.NewRunInputRequestRepository(dbBundle.Gorm), runrepository.NewRunRequestRepository(dbBundle.Gorm),
		sessRepository, convMsgRepository, llmSvc, spSvc, eventPub,
	)
	runStreamSvc := runservice.NewRunStreamService(runSvc, redisClient)

	r := gin.New()
	r.Use(gin.Logger())
	r.Use(web.RecoveryMiddleware())
	r.Use(filter.AuthPrecheckMiddleware(authSvc, props))
	r.Use(filter.UploadAdmissionMiddleware())

	web.NewHealthAPI().RegisterRoutes(r)
	authctl.NewAuthAPI(authSvc, orgSvc, props).RegisterRoutes(r)
	orgctl.NewOrgAPI(orgSvc).RegisterRoutes(r)
	spctl.NewSystemPromptAPI(spSvc).RegisterRoutes(r)
	prefctl.NewPreferenceAPI(prefSvc).RegisterRoutes(r)
	llmctl.NewLlmAPI(llmSvc).RegisterRoutes(r)
	projctl.NewProjectAPI(projSvc).RegisterRoutes(r)
	sessctl.NewSessionAPI(sessSvc).RegisterRoutes(r)
	msgctl.NewMessageAPI(msgSvc).RegisterRoutes(r)
	filectl.NewSessionFileAPI(fileSvc).RegisterRoutes(r)
	mcpctl.NewMcpAPI(mcpSvc).RegisterRoutes(r)
	subctl.NewSubagentAPI(subSvc).RegisterRoutes(r)
	skillctl.NewSkillAPI(skillSvc, personalSkillSvc).RegisterRoutes(r)
	kbctl.NewKnowledgeAPI(kbSvc, kbDocSvc, kbSearchSvc).RegisterRoutes(r)
	kbctl.NewProjectKnowledgeAPI(kbSvc).RegisterRoutes(r)
	toolctl.NewToolAPI(toolGovSvc).RegisterRoutes(r)
	runctl.NewRunAPI(runSvc, runStreamSvc, reasoningSvc).RegisterRoutes(r)

	return r
}

func initSecretCipher(props *config.AthenaProperties) (*crypto.SecretCipher, error) {
	if props != nil && props.MCP.SecretKey != "" {
		return crypto.FromEncodedKey(props.MCP.SecretKey, props.MCP.SecretKeyVersion)
	}
	return crypto.FromEnvironment()
}
