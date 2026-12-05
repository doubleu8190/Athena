package service

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	llmrepository "athena-golang/src/llm/repository"
	llmmodel "athena-golang/src/llm/model"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type lsRes struct{ n int64 }

func (r lsRes) LastInsertId() (int64, error) { return 0, nil }
func (r lsRes) RowsAffected() (int64, error) { return r.n, nil }

type lsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *lsRows) Columns() []string { return r.cols }
func (r *lsRows) Close() error      { return nil }
func (r *lsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type lsHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	lsOnce sync.Once
	lsMu   sync.Mutex
	lsHs   = map[string]*lsHandler{}
)

type lsDrv struct{}

func (d *lsDrv) Open(dsn string) (driver.Conn, error) {
	lsMu.Lock()
	h := lsHs[dsn]
	lsMu.Unlock()
	return &lsConn{h: h}, nil
}

type lsConn struct{ h *lsHandler }

func (c *lsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *lsConn) Close() error                        { return nil }
func (c *lsConn) Begin() (driver.Tx, error)           { return &lsTx{}, nil }
func (c *lsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &lsTx{}, nil
}
func (c *lsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return lsRes{n: 1}, nil
}
func (c *lsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &lsRows{}, nil
}

type lsTx struct{}

func (t *lsTx) Commit() error   { return nil }
func (t *lsTx) Rollback() error { return nil }

func openLlmSvcDB(t *testing.T, h *lsHandler) *gorm.DB {
	t.Helper()
	lsOnce.Do(func() { sql.Register("llm_svc_mock_pg", &lsDrv{}) })
	lsMu.Lock()
	lsHs[t.Name()] = h
	lsMu.Unlock()
	t.Cleanup(func() { lsMu.Lock(); delete(lsHs, t.Name()); lsMu.Unlock() })
	sqlDB, _ := sql.Open("llm_svc_mock_pg", t.Name())
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	return db
}

func TestModelProfileServiceFull(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.NewSecretCipher(bytes.Repeat([]byte{0x11}, 32), 1)
	sealed, _ := cipher.Seal("p1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-abc"})

	defaultID := "p1"
	compProfID := "p2"
	subagentCnt := int64(0)
	profileFound := true

	db := openLlmSvcDB(t, &lsHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &lsRows{cols: []string{"count"}, data: [][]driver.Value{{subagentCnt}}}, nil
			}
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				return &lsRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}},
				}, nil
			case strings.Contains(ql, `from "users"`):
				return &lsRows{
					cols: []string{"id", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"admin1", "active", "super_admin", "local", now, now}},
				}, nil
			case strings.Contains(ql, "select d.profile_id"):
				if defaultID == "" {
					return &lsRows{cols: []string{"profile_id"}}, nil
				}
				return &lsRows{cols: []string{"profile_id"}, data: [][]driver.Value{{defaultID}}}, nil
			case strings.Contains(ql, `from "llm_default_model_profile"`):
				if defaultID == "" {
					return &lsRows{cols: []string{"singleton_id", "profile_id"}}, nil
				}
				return &lsRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), defaultID}}}, nil
			case strings.Contains(ql, `from "llm_current_compression_policy"`):
				return &lsRows{cols: []string{"singleton_id", "policy_version_id"}, data: [][]driver.Value{{int64(1), "cp1"}}}, nil
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &lsRows{
					cols: []string{"id", "compression_model_profile_id", "trigger_tokens", "recent_ratio", "recent_token_cap", "summary_ratio", "summary_token_cap", "created_at"},
					data: [][]driver.Value{{"cp1", compProfID, int64(48000), 0.25, int64(20000), 0.08, int64(4000), now}},
				}, nil
			default:
				if !profileFound {
					return &lsRows{cols: []string{"id"}}, nil
				}
				return &lsRows{
					cols: []string{
						"id", "name", "protocol", "base_url", "model",
						"api_key_ciphertext", "api_key_nonce", "api_key_key_version",
						"context_window_tokens", "tokenizer_encoding", "supports_stream", "supports_tools",
						"supports_parallel_tool_calls", "max_output_tokens", "request_timeout_seconds",
						"execution_timeout_seconds", "max_concurrency", "enabled", "visible_to_users",
						"supports_vision", "version", "created_at", "updated_at",
					},
					data: [][]driver.Value{{
						"p1", "GPT-4o", "chat_completions", "https://api.local/v1", "gpt-4o",
						sealed.Ciphertext, sealed.Nonce, int64(1),
						int64(128000), "o200k_base", true, true,
						false, int64(4096), int64(60),
						int64(300), int64(4), true, true,
						false, int64(1), now, now,
					}},
				}, nil
			}
		},
	})

	svc := NewModelProfileService(
		db,
		llmrepository.NewLlmModelProfileVersionRepository(db),
		llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db),
		llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db),
		orgrepository.NewUserRepository(db),
		cipher,
	)

	actor := &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	// Forbidden when nil actor
	if _, err := svc.ListWithDefault(nil); err == nil {
		t.Fatalf("expected forbidden")
	}

	// ListWithDefault & ListUserCatalog
	list, err := svc.ListWithDefault(actor)
	if err != nil || len(list.Items) != 1 || list.DefaultProfileID == nil || *list.DefaultProfileID != "p1" {
		t.Fatalf("ListWithDefault failed: %+v %v", list, err)
	}
	cat, err := svc.ListUserCatalog()
	if err != nil || len(cat.Items) != 1 || !cat.Items[0].IsDefault {
		t.Fatalf("ListUserCatalog failed: %+v %v", cat, err)
	}

	// Create
	ctxWin, maxOut := 128000, 4096
	enc := "o200k_base"
	tr := true
	fa := false
	reqT, execT, conc := 60, 300, 4
	if _, err := svc.Create(actor, nil); err == nil {
		t.Fatalf("expected error on nil req")
	}
	created, err := svc.Create(actor, &llmmodel.ModelProfileCreateRequest{
		Name:                      "Claude",
		BaseURL:                   "https://api.local/v1",
		Model:                     "claude-3",
		APIKey:                    "tok-xyz",
		ContextWindowTokens:       &ctxWin,
		TokenizerEncoding:         &enc,
		SupportsStream:            &tr,
		SupportsTools:             &tr,
		SupportsParallelToolCalls: &fa,
		MaxOutputTokens:           &maxOut,
		RequestTimeoutSeconds:     &reqT,
		ExecutionTimeoutSeconds:   &execT,
		MaxConcurrency:            &conc,
		VisibleToUsers:            &tr,
		SupportsVision:            &fa,
	})
	if err != nil || created.Name != "Claude" {
		t.Fatalf("Create failed: %+v %v", created, err)
	}

	// SetEnabled: cannot disable when default
	if _, err := svc.SetEnabled(actor, "p1", nil); err == nil {
		t.Fatalf("expected invalid on nil enabled")
	}
	if _, err := svc.SetEnabled(actor, "", &tr); err == nil {
		t.Fatalf("expected invalid on empty id")
	}
	if _, err := svc.SetEnabled(actor, "p1", &fa); err == nil {
		t.Fatalf("expected conflict when disabling default")
	}
	defaultID = "other"
	if res, err := svc.SetEnabled(actor, "p1", &fa); err != nil || res.Enabled {
		t.Fatalf("SetEnabled false failed: %+v %v", res, err)
	}
	if res, err := svc.SetEnabled(actor, "p1", &tr); err != nil || !res.Enabled {
		t.Fatalf("SetEnabled true failed: %+v %v", res, err)
	}

	// Update: version conflict, default conflict, compression conflict, full success
	badVer := 99
	if _, err := svc.Update(actor, "p1", &llmmodel.ModelProfileUpdatePatch{ExpectedVersion: &badVer, HasName: true, Name: "New"}); err == nil {
		t.Fatalf("expected version conflict")
	}
	okVer := 1
	newKey := "tok-new"
	temp := 0.3
	lbl := "fast"
	desc := "d"
	upd, err := svc.Update(actor, "p1", &llmmodel.ModelProfileUpdatePatch{
		ExpectedVersion: &okVer, HasName: true, Name: "GPT-New",
		HasBaseURL: true, BaseURL: "https://api.local/v2",
		HasModel: true, Model: "gpt-4.1",
		HasAPIKey: true, APIKey: &newKey,
		HasContextWindowTokens: true, ContextWindowTokens: 64000,
		HasTokenizerEncoding: true, TokenizerEncoding: "cl100k_base",
		HasSupportsStream: true, SupportsStream: true,
		HasSupportsTools: true, SupportsTools: true,
		HasSupportsParallelTools: true, SupportsParallelToolCalls: true,
		HasMaxOutputTokens: true, MaxOutputTokens: 2048,
		HasRequestTimeoutSeconds: true, RequestTimeoutSeconds: 45,
		HasExecutionTimeoutSecs: true, ExecutionTimeoutSeconds: 180,
		HasMaxConcurrency: true, MaxConcurrency: 2,
		HasTemperature: true, Temperature: &temp,
		HasEnabled: true, Enabled: true,
		HasVisibleToUsers: true, VisibleToUsers: true,
		HasScenarioLabel: true, ScenarioLabel: &lbl,
		HasScenarioDescription: true, ScenarioDescription: &desc,
		HasSupportsVision: true, SupportsVision: true,
	})
	if err != nil || upd.Version != 2 {
		t.Fatalf("Update failed: %+v %v", upd, err)
	}

	// Compression conflict on disable
	compProfID = "p1"
	if _, err := svc.Update(actor, "p1", &llmmodel.ModelProfileUpdatePatch{HasEnabled: true, Enabled: false}); err == nil {
		t.Fatalf("expected compression conflict")
	}
	compProfID = "p2"

	// Delete: subagent conflict then success
	subagentCnt = 1
	if err := svc.Delete(actor, "p1"); err == nil {
		t.Fatalf("expected subagent conflict")
	}
	subagentCnt = 0
	if err := svc.Delete(actor, "p1"); err != nil {
		t.Fatalf("Delete failed: %v", err)
	}

	// SetDefault
	if res, err := svc.SetDefault(actor, "p1"); err != nil || res.ID != "p1" {
		t.Fatalf("SetDefault failed: %+v %v", res, err)
	}

	// Compression policy get/set
	if cp, err := svc.GetCompressionPolicy(actor); err != nil || cp.ID == nil {
		t.Fatalf("GetCompressionPolicy failed: %+v %v", cp, err)
	}
	if _, err := svc.GetCurrentCompressionPolicyEntity(); err != nil {
		t.Fatalf("GetCurrentCompressionPolicyEntity failed: %v", err)
	}
	if e, err := svc.GetCompressionPolicyEntity(""); err != nil || e != nil {
		t.Fatalf("GetCompressionPolicyEntity empty failed")
	}
	if e, err := svc.GetCompressionPolicyEntity("cp1"); err != nil || e == nil {
		t.Fatalf("GetCompressionPolicyEntity failed")
	}
	tt, rc, sc := int64(32000), int64(10000), int64(2000)
	rr, sr := 0.2, 0.1
	if _, err := svc.SetCompressionPolicy(actor, nil); err == nil {
		t.Fatalf("expected error on nil compression req")
	}
	if cp, err := svc.SetCompressionPolicy(actor, &llmmodel.CompressionPolicyRequest{
		CompressionModelProfileID: "p1",
		TriggerTokens:             &tt,
		RecentRatio:               &rr,
		RecentTokenCap:            &rc,
		SummaryRatio:              &sr,
		SummaryTokenCap:           &sc,
	}); err != nil || cp.ID == nil {
		t.Fatalf("SetCompressionPolicy failed: %+v %v", cp, err)
	}

	// BuildModelSnapshot & ResolveRuntimeCredentials
	defaultID = "p1"
	if snap, err := svc.BuildModelSnapshot(""); err != nil || snap.ID != "p1" {
		t.Fatalf("BuildModelSnapshot default failed: %+v %v", snap, err)
	}
	if rt, err := svc.ResolveRuntimeCredentials("p1"); err != nil || rt.APIKey != "tok-abc" {
		t.Fatalf("ResolveRuntimeCredentials failed: %+v %v", rt, err)
	}

	// Missing profile
	profileFound = false
	if _, err := svc.BuildModelSnapshot("p1"); err == nil {
		t.Fatalf("expected not found")
	}
}
