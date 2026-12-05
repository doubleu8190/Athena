package controller

import (
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	authrepository "athena-golang/src/auth/repository"
	llmrepository "athena-golang/src/llm/repository"
	llmservice "athena-golang/src/llm/service"
	msgrepository "athena-golang/src/message/repository"
	orgrepository "athena-golang/src/org/repository"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	"athena-golang/src/security/crypto"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"
	sprepository "athena-golang/src/systemprompt/repository"
	spservice "athena-golang/src/systemprompt/service"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestRunControllerErrorBranches(t *testing.T) {
	gin.SetMode(gin.TestMode)
	rcOnce.Do(func() { sql.Register("run_ctl_mock_pg", &rcDrv{}) })
	rcMu.Lock()
	rcHs[t.Name()] = &rcH{
		queryFn: func(string, []driver.NamedValue) (driver.Rows, error) {
			return nil, errors.New("db err")
		},
	}
	rcMu.Unlock()
	t.Cleanup(func() { rcMu.Lock(); delete(rcHs, t.Name()); rcMu.Unlock() })

	sqlDB, _ := sql.Open("run_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	cipher, _ := crypto.FromEncodedKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1)
	llmSvc := llmservice.NewModelProfileService(db, llmrepository.NewLlmModelProfileVersionRepository(db), llmrepository.NewLlmDefaultModelProfileRepository(db), llmrepository.NewLlmCompressionPolicyVersionRepository(db), llmrepository.NewLlmCurrentCompressionPolicyRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db), cipher)
	spSvc := spservice.NewSystemPromptService(db, sprepository.NewSystemPromptVersionRepository(db), sprepository.NewSystemPromptSettingRepository(db), authrepository.NewAuthSessionRepository(db), orgrepository.NewUserRepository(db))
	rm := runrepository.NewRunRepository(db)
	em := runrepository.NewRunEventRepository(db)
	pub := runservice.NewRunEventPublisher(db, rm, em, nil)
	runSvc := runservice.NewRunService(db, rm, em, runrepository.NewRunToolCallRepository(db), runrepository.NewRunInputRequestRepository(db), runrepository.NewRunRequestRepository(db), sessrepository.NewSessionRepository(db), msgrepository.NewConversationMessageRepository(db), llmSvc, spSvc, pub)
	ctl := NewRunController(runSvc, runservice.NewRunStreamService(runSvc, nil), runservice.NewRunReasoningService(rm, runrepository.NewRunReasoningRepository(db)))

	withAuth := false
	r := gin.New()
	r.Use(func(c *gin.Context) {
		if withAuth {
			c.Set(filter.PreAuthContextAttr, &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}, SessionID: "as1"})
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	routes := []struct{ method, path, body string }{
		{http.MethodPost, "/api/v1/sessions/s1/runs", `{"content":"hi"}`},
		{http.MethodGet, "/api/v1/sessions/s1/runs", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1/reasoning", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1/events", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1/stream", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1/tool-calls", ""},
		{http.MethodGet, "/api/v1/sessions/s1/runs/r1/tool-calls/tc1", ""},
		{http.MethodPost, "/api/v1/sessions/s1/runs/r1/cancel", ""},
		{http.MethodPost, "/api/v1/sessions/s1/runs/r1/retry", `{"request_id":"q1"}`},
		{http.MethodPost, "/api/v1/sessions/s1/runs/r1/tool-calls/tc1/approval", `{"decision":"approve"}`},
		{http.MethodPost, "/api/v1/sessions/s1/runs/r1/answer", `{"answer":"yes"}`},
	}

	for _, rt := range routes {
		req := httptest.NewRequest(rt.method, rt.path, strings.NewReader(rt.body))
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s %s expected 401, got %d", rt.method, rt.path, w.Code)
		}
	}

	withAuth = true
	for _, rt := range routes {
		if rt.body != "" {
			reqBad := httptest.NewRequest(rt.method, rt.path, strings.NewReader("{bad"))
			reqBad.Header.Set("Content-Type", "application/json")
			wBad := httptest.NewRecorder()
			r.ServeHTTP(wBad, reqBad)
			if wBad.Code < 400 {
				t.Fatalf("%s %s bad json expected 4xx, got %d", rt.method, rt.path, wBad.Code)
			}
		}
		req := httptest.NewRequest(rt.method, rt.path, strings.NewReader(rt.body))
		if rt.body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if strings.HasSuffix(rt.path, "/stream") {
			req.Header.Set("Last-Event-ID", "5")
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if !strings.HasSuffix(rt.path, "/stream") && w.Code < 400 {
			t.Fatalf("%s %s expected error, got %d", rt.method, rt.path, w.Code)
		}
	}
}
