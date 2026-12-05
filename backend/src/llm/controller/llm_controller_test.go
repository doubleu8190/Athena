package controller

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type lcRes struct{ n int64 }

func (r lcRes) LastInsertId() (int64, error) { return 0, nil }
func (r lcRes) RowsAffected() (int64, error) { return r.n, nil }

type lcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *lcRows) Columns() []string { return r.cols }
func (r *lcRows) Close() error      { return nil }
func (r *lcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type lcHandler struct {
	queryFn func(q string, args []driver.NamedValue) (driver.Rows, error)
}

var (
	lcOnce sync.Once
	lcMu   sync.Mutex
	lcHs   = map[string]*lcHandler{}
)

type lcDrv struct{}

func (d *lcDrv) Open(dsn string) (driver.Conn, error) {
	lcMu.Lock()
	h := lcHs[dsn]
	lcMu.Unlock()
	return &lcConn{h: h}, nil
}

type lcConn struct{ h *lcHandler }

func (c *lcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *lcConn) Close() error                        { return nil }
func (c *lcConn) Begin() (driver.Tx, error)           { return &lcTx{}, nil }
func (c *lcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &lcTx{}, nil
}
func (c *lcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return lcRes{n: 1}, nil
}
func (c *lcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &lcRows{}, nil
}

type lcTx struct{}

func (t *lcTx) Commit() error   { return nil }
func (t *lcTx) Rollback() error { return nil }

func TestLlmController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	cipher, _ := crypto.NewSecretCipher(bytes.Repeat([]byte{0x22}, 32), 1)
	sealed, _ := cipher.Seal("p1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "tok-1"})

	lcOnce.Do(func() { sql.Register("llm_ctl_mock_pg", &lcDrv{}) })
	lcMu.Lock()
	lcHs[t.Name()] = &lcHandler{
		queryFn: func(q string, args []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			if strings.Contains(ql, "count(*)") {
				return &lcRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			}
			switch {
			case strings.Contains(ql, `from "auth_sessions"`):
				return &lcRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "admin1", "h", now.Add(time.Hour), now}},
				}, nil
			case strings.Contains(ql, `from "users"`):
				return &lcRows{
					cols: []string{"id", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"admin1", "active", "super_admin", "local", now, now}},
				}, nil
			case strings.Contains(ql, "select d.profile_id"):
				return &lcRows{cols: []string{"profile_id"}, data: [][]driver.Value{{"other"}}}, nil
			case strings.Contains(ql, `from "llm_default_model_profile"`):
				return &lcRows{cols: []string{"singleton_id", "profile_id"}, data: [][]driver.Value{{int64(1), "other"}}}, nil
			case strings.Contains(ql, `from "llm_current_compression_policy"`):
				return &lcRows{cols: []string{"singleton_id", "policy_version_id"}}, nil
			case strings.Contains(ql, "llm_compression_policy_versions"):
				return &lcRows{cols: []string{"id"}}, nil
			default:
				return &lcRows{
					cols: []string{
						"id", "name", "protocol", "base_url", "model",
						"api_key_ciphertext", "api_key_nonce", "api_key_key_version",
						"context_window_tokens", "tokenizer_encoding", "supports_stream", "supports_tools",
						"supports_parallel_tool_calls", "max_output_tokens", "request_timeout_seconds",
						"execution_timeout_seconds", "max_concurrency", "enabled", "visible_to_users",
						"supports_vision", "version", "created_at", "updated_at",
					},
					data: [][]driver.Value{{
						"p1", "GPT", "chat_completions", "https://api.local/v1", "gpt-4o",
						sealed.Ciphertext, sealed.Nonce, int64(1),
						int64(128000), "o200k_base", true, true,
						false, int64(4096), int64(60),
						int64(300), int64(4), true, true,
						false, int64(1), now, now,
					}},
				}, nil
			}
		},
	}
	lcMu.Unlock()
	t.Cleanup(func() { lcMu.Lock(); delete(lcHs, t.Name()); lcMu.Unlock() })

	sqlDB, _ := sql.Open("llm_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := llmservice.NewModelProfileService(
		db,
		llmrepository.NewLlmModelProfileVersionRepository(db),
		llmrepository.NewLlmDefaultModelProfileRepository(db),
		llmrepository.NewLlmCompressionPolicyVersionRepository(db),
		llmrepository.NewLlmCurrentCompressionPolicyRepository(db),
		authrepository.NewAuthSessionRepository(db),
		orgrepository.NewUserRepository(db),
		cipher,
	)
	ctl := NewLlmController(svc)

	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	// Unauth -> 401
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/models", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth models: %d", w.Code)
	}

	authCtx = &secmodel.AuthContext{SessionID: "ses1", User: secmodel.AuthUser{ID: "admin1", Role: secmodel.UserRoleSuperAdmin}}
	for _, tc := range []struct {
		m, p, b string
		want    int
	}{
		{http.MethodGet, "/api/v1/admin/llm/model-profiles", "", http.StatusOK},
		{http.MethodPost, "/api/v1/admin/llm/model-profiles", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPost, "/api/v1/admin/llm/model-profiles", `{"name":"GPT","base_url":"https://api.local/v1","model":"gpt-4o","api_key":"tok","context_window_tokens":8192,"max_output_tokens":1024}`, http.StatusCreated},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/p1/enabled", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/p1/enabled", `{"enabled":true}`, http.StatusOK},
		{http.MethodPatch, "/api/v1/admin/llm/model-profiles/p1", `{}`, http.StatusUnprocessableEntity},
		{http.MethodPatch, "/api/v1/admin/llm/model-profiles/p1", `{"name":"GPT2"}`, http.StatusOK},
		{http.MethodDelete, "/api/v1/admin/llm/model-profiles/p1", "", http.StatusNoContent},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/default", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/admin/llm/model-profiles/default", `{"profile_id":"p1"}`, http.StatusOK},
		{http.MethodGet, "/api/v1/admin/llm/compression-policy", "", http.StatusOK},
		{http.MethodPut, "/api/v1/admin/llm/compression-policy", "{bad", http.StatusUnprocessableEntity},
		{http.MethodPut, "/api/v1/admin/llm/compression-policy", `{"compression_model_profile_id":"p1"}`, http.StatusOK},
		{http.MethodGet, "/api/v1/models", "", http.StatusOK},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(tc.m, tc.p, strings.NewReader(tc.b)))
		if w.Code != tc.want {
			t.Fatalf("%s %s = %d, want %d (body=%s)", tc.m, tc.p, w.Code, tc.want, w.Body.String())
		}
	}
}
