package service

import (
	"bufio"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	authrepository "athena-golang/src/auth/repository"
	authmodel "athena-golang/src/auth/model"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"

	"github.com/redis/go-redis/v9"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type asRes struct{ n int64 }

func (r asRes) LastInsertId() (int64, error) { return 0, nil }
func (r asRes) RowsAffected() (int64, error) { return r.n, nil }

type asRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *asRows) Columns() []string { return r.cols }
func (r *asRows) Close() error      { return nil }
func (r *asRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type asSQLHandler struct {
	queryFn func(query string, args []driver.NamedValue) (driver.Rows, error)
	execFn  func(query string, args []driver.NamedValue) (driver.Result, error)
}

var (
	asDrvOnce sync.Once
	asHMu     sync.Mutex
	asHs      = map[string]*asSQLHandler{}
)

type asSQLDriver struct{}

func (d *asSQLDriver) Open(dsn string) (driver.Conn, error) {
	asHMu.Lock()
	h := asHs[dsn]
	asHMu.Unlock()
	return &asSQLConn{h: h}, nil
}

type asSQLConn struct{ h *asSQLHandler }

func (c *asSQLConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *asSQLConn) Close() error                        { return nil }
func (c *asSQLConn) Begin() (driver.Tx, error)           { return &asSQLTx{}, nil }
func (c *asSQLConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &asSQLTx{}, nil
}
func (c *asSQLConn) ExecContext(_ context.Context, q string, a []driver.NamedValue) (driver.Result, error) {
	if c.h != nil && c.h.execFn != nil {
		return c.h.execFn(q, a)
	}
	return asRes{n: 1}, nil
}
func (c *asSQLConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &asRows{}, nil
}

type asSQLTx struct{}

func (t *asSQLTx) Commit() error   { return nil }
func (t *asSQLTx) Rollback() error { return nil }

func openAuthServiceDB(t *testing.T, h *asSQLHandler) *gorm.DB {
	t.Helper()
	asDrvOnce.Do(func() { sql.Register("auth_svc_mock_pg", &asSQLDriver{}) })
	dsn := t.Name()
	asHMu.Lock()
	asHs[dsn] = h
	asHMu.Unlock()
	t.Cleanup(func() {
		asHMu.Lock()
		delete(asHs, dsn)
		asHMu.Unlock()
	})
	sqlDB, err := sql.Open("auth_svc_mock_pg", dsn)
	if err != nil {
		t.Fatalf("sql.Open: %v", err)
	}
	t.Cleanup(func() { _ = sqlDB.Close() })
	db, err := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger:                 logger.Discard,
		SkipDefaultTransaction: true,
	})
	if err != nil {
		t.Fatalf("gorm.Open: %v", err)
	}
	return db
}

// newPipeRedisClient creates an in-memory go-redis client backed by net.Pipe (zero sockets).
func newPipeRedisClient(t *testing.T, handler func(args []string) string) *redis.Client {
	t.Helper()
	client := redis.NewClient(&redis.Options{
		Addr:     "pipe:6379",
		Protocol: 2,
		Dialer: func(ctx context.Context, network, addr string) (net.Conn, error) {
			c1, c2 := net.Pipe()
			go func() {
				defer c2.Close()
				r := bufio.NewReader(c2)
				for {
					line, err := r.ReadString('\n')
					if err != nil {
						return
					}
					if strings.HasPrefix(line, "*") {
						var n int
						for _, ch := range strings.TrimSpace(line[1:]) {
							n = n*10 + int(ch-'0')
						}
						args := make([]string, 0, n)
						for i := 0; i < n; i++ {
							_, _ = r.ReadString('\n')
							val, _ := r.ReadString('\n')
							args = append(args, strings.TrimRight(val, "\r\n"))
						}
						resp := handler(args)
						_, _ = c2.Write([]byte(resp))
					}
				}
			}()
			return c1, nil
		},
	})
	t.Cleanup(func() { _ = client.Close() })
	return client
}

func TestRateLimiterAndOAuthStateStore(t *testing.T) {
	// Memory rate limiter
	rl := NewLoginRateLimiter(nil, false)
	ok, err := rl.Consume("k1", 2, time.Minute)
	if err != nil || !ok {
		t.Fatalf("first consume failed: %v %v", ok, err)
	}
	ok, err = rl.Consume("k1", 2, time.Minute)
	if err != nil || !ok {
		t.Fatalf("second consume failed: %v %v", ok, err)
	}
	ok, err = rl.Consume("k1", 2, time.Minute)
	if err != nil || ok {
		t.Fatalf("third consume should be limited")
	}
	if err := rl.Reset("k1"); err != nil {
		t.Fatalf("Reset failed: %v", err)
	}
	ok, err = rl.Consume("k1", 2, time.Minute)
	if err != nil || !ok {
		t.Fatalf("post-reset consume failed")
	}

	// Production without Redis -> error
	rlProd := NewLoginRateLimiter(nil, true)
	if _, err := rlProd.Consume("k1", 2, time.Minute); err == nil {
		t.Fatalf("expected error in production without redis")
	}

	// Redis rate limiter via net.Pipe
	rc := newPipeRedisClient(t, func(args []string) string {
		if len(args) == 0 {
			return "+OK\r\n"
		}
		switch strings.ToUpper(args[0]) {
		case "HELLO":
			return "-ERR unknown command\r\n"
		case "CLIENT", "SET":
			return "+OK\r\n"
		case "EVALSHA":
			return "-NOSCRIPT No matching script\r\n"
		case "EVAL":
			return ":1\r\n"
		case "DEL":
			return ":1\r\n"
		default:
			return "+OK\r\n"
		}
	})
	rlRedis := NewLoginRateLimiter(rc, true)
	if ok, err := rlRedis.Consume("rk", 5, time.Second); err != nil || !ok {
		t.Fatalf("redis consume failed: %v %v", ok, err)
	}
	if err := rlRedis.Reset("rk"); err != nil {
		t.Fatalf("redis reset failed: %v", err)
	}

	// ValidateSafeReturnTo
	if got, err := ValidateSafeReturnTo(""); err != nil || got != "/" {
		t.Fatalf("empty return_to: %q %v", got, err)
	}
	if got, err := ValidateSafeReturnTo("/chat?id=1"); err != nil || got != "/chat?id=1" {
		t.Fatalf("valid return_to: %q %v", got, err)
	}
	for _, bad := range []string{"//other.local", "https://other.local", "/a\nb", "/a\\b", "/" + strings.Repeat("a", maxReturnToLength+5)} {
		if _, err := ValidateSafeReturnTo(bad); err == nil {
			t.Fatalf("expected invalid_return_to for %q", bad)
		}
	}

	// Memory OAuthStateStore
	st := NewOAuthStateStore(nil, false)
	state, err := st.Issue("feishu", "/app")
	if err != nil || state == "" {
		t.Fatalf("Issue failed: %v", err)
	}
	payload, err := st.Consume(state, "feishu")
	if err != nil || payload == nil || payload.ReturnTo != "/app" {
		t.Fatalf("Consume failed: %+v %v", payload, err)
	}
	// Replay -> nil
	if p2, err := st.Consume(state, "feishu"); err != nil || p2 != nil {
		t.Fatalf("expected nil on replay")
	}
	if pBad, err := st.Consume("bad state", "feishu"); err != nil || pBad != nil {
		t.Fatalf("expected nil on invalid token")
	}
	if pLong, err := st.Consume(strings.Repeat("a", maxStateLength+1), "feishu"); err != nil || pLong != nil {
		t.Fatalf("expected nil on too-long token")
	}
	// Production without Redis -> error
	stProd := NewOAuthStateStore(nil, true)
	if _, err := stProd.Issue("feishu", "/"); err == nil {
		t.Fatalf("expected error in production without redis")
	}
	if _, err := stProd.Consume("validstate", "feishu"); err == nil {
		t.Fatalf("expected consume error in production without redis")
	}

	// Redis OAuthStateStore via net.Pipe
	var savedState string
	rcState := newPipeRedisClient(t, func(args []string) string {
		if len(args) == 0 {
			return "+OK\r\n"
		}
		switch strings.ToUpper(args[0]) {
		case "HELLO":
			return "-ERR unknown command\r\n"
		case "SET":
			if len(args) >= 3 {
				savedState = args[2]
			}
			return "+OK\r\n"
		case "EVALSHA":
			return "-NOSCRIPT\r\n"
		case "EVAL":
			if savedState == "" {
				return "$-1\r\n"
			}
			v := savedState
			savedState = ""
			return "$" + itoa(len(v)) + "\r\n" + v + "\r\n"
		default:
			return "+OK\r\n"
		}
	})
	stRedis := NewOAuthStateStore(rcState, true)
	rState, err := stRedis.Issue("feishu", "/home")
	if err != nil {
		t.Fatalf("redis Issue failed: %v", err)
	}
	rPayload, err := stRedis.Consume(rState, "feishu")
	if err != nil || rPayload == nil || rPayload.ReturnTo != "/home" {
		t.Fatalf("redis Consume failed: %+v %v", rPayload, err)
	}
	if rPayload2, err := stRedis.Consume(rState, "feishu"); err != nil || rPayload2 != nil {
		t.Fatalf("redis replay should return nil")
	}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}

type feishuRTFunc func(*http.Request) (*http.Response, error)

func (f feishuRTFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestAuthServiceFlows(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	hasher := crypto.NewArgon2PasswordHasher()
	pwHash, err := hasher.HashPassword("ValidPass12345")
	if err != nil {
		t.Fatalf("HashPassword: %v", err)
	}

	userProvider := "local"
	userStatus := "active"
	userFound := true
	sessionFound := true
	sessionExpires := now.Add(time.Hour) // < half of 7d -> triggers ExtendExpiry

	db := openAuthServiceDB(t, &asSQLHandler{
		queryFn: func(query string, args []driver.NamedValue) (driver.Rows, error) {
			q := strings.ToLower(query)
			switch {
			case strings.Contains(q, `from "auth_sessions"`):
				if !sessionFound {
					return &asRows{cols: []string{"id"}}, nil
				}
				return &asRows{
					cols: []string{"id", "user_id", "token_hash", "expires_at", "created_at"},
					data: [][]driver.Value{{"ses1", "u1", "h", sessionExpires, now}},
				}, nil
			case strings.Contains(q, "count(*)"):
				return &asRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(q, `from "users"`):
				if !userFound {
					return &asRows{cols: []string{"id"}}, nil
				}
				return &asRows{
					cols: []string{"id", "email", "password_hash", "display_name", "status", "role", "auth_provider", "created_at", "updated_at"},
					data: [][]driver.Value{{"u1", "alice@corp.local", pwHash, "Alice", userStatus, "member", userProvider, now, now}},
				}, nil
			default:
				return &asRows{}, nil
			}
		},
	})

	props := &config.AthenaProperties{
		Env:             "development",
		AuthMockEnabled: true,
		Feishu: config.FeishuProperties{
			Enabled:     true,
			AppID:       "app1",
			AppSecret:   "val1",
			RedirectURI: "https://app.local/cb",
			BaseURL:     "https://feishu.local",
		},
	}
	fc := orgclient.NewFeishuClient(props.Feishu)
	um := orgrepository.NewUserRepository(db)
	dm := orgrepository.NewDepartmentRepository(db)
	udm := orgrepository.NewUserDepartmentRepository(db)
	dasm := orgrepository.NewDeptAdminScopeRepository(db)
	asm := authrepository.NewAuthSessionRepository(db)
	orgSvc := orgservice.NewOrgService(db, um, dm, udm, dasm, asm, fc)

	svc := NewAuthService(db, um, asm, orgSvc, fc, NewOAuthStateStore(nil, false), NewLoginRateLimiter(nil, false), hasher, props)

	// Providers
	prov := svc.GetProviders()
	if !prov.FeishuEnabled || !prov.LocalLoginEnabled || !prov.MockEnabled {
		t.Fatalf("unexpected providers: %+v", prov)
	}

	// Authenticate
	if ctx, err := svc.Authenticate(""); err != nil || ctx != nil {
		t.Fatalf("empty token should return nil")
	}
	authCtx, err := svc.Authenticate("valid-token")
	if err != nil || authCtx == nil || authCtx.User.ID != "u1" {
		t.Fatalf("Authenticate failed: %+v %v", authCtx, err)
	}
	// VerifyActiveSessionUser
	if u, err := svc.VerifyActiveSessionUser("", ""); err != nil || u != nil {
		t.Fatalf("empty VerifyActiveSessionUser should be nil")
	}
	if u, err := svc.VerifyActiveSessionUser("u1", "ses1"); err != nil || u == nil {
		t.Fatalf("VerifyActiveSessionUser failed: %+v %v", u, err)
	}

	// Login success (rememberMe true & false) + bad password + bad email
	issued, err := svc.Login("alice@corp.local", "ValidPass12345", true, "127.0.0.1")
	if err != nil || issued.MaxAgeSeconds != RememberSessionSeconds {
		t.Fatalf("Login rememberMe failed: %+v %v", issued, err)
	}
	if _, err := svc.Login("alice@corp.local", "wrong", false, "127.0.0.1"); err == nil {
		t.Fatalf("expected invalid_credentials on wrong password")
	}
	if _, err := svc.Login("not-an-email", "ValidPass12345", false, "127.0.0.1"); err == nil {
		t.Fatalf("expected invalid_credentials on bad email")
	}
	if _, err := svc.Login("alice@corp.local", "", false, "127.0.0.1"); err == nil {
		t.Fatalf("expected invalid_credentials on empty password")
	}

	// Logout
	if err := svc.Logout(""); err != nil {
		t.Fatalf("Logout empty failed: %v", err)
	}
	if err := svc.Logout("tok"); err != nil {
		t.Fatalf("Logout failed: %v", err)
	}

	// GetMe & UpdateMe
	me, err := svc.GetMe(authCtx)
	if err != nil || me.ID != "u1" {
		t.Fatalf("GetMe failed: %+v %v", me, err)
	}
	newName := "Alice Updated"
	meUpd, err := svc.UpdateMe(authCtx, &newName)
	if err != nil || meUpd.DisplayName == nil || *meUpd.DisplayName != "Alice Updated" {
		t.Fatalf("UpdateMe failed: %+v %v", meUpd, err)
	}
	badName := "bad\x00name"
	if _, err := svc.UpdateMe(authCtx, &badName); err == nil {
		t.Fatalf("expected display_name_invalid")
	}

	// ChangePassword
	if err := svc.ChangePassword(authCtx, "ValidPass12345", "NewStrongPass123!"); err != nil {
		t.Fatalf("ChangePassword failed: %v", err)
	}
	if err := svc.ChangePassword(authCtx, "wrong", "NewStrongPass123!"); err == nil {
		t.Fatalf("expected current_password_invalid")
	}
	if err := svc.ChangePassword(authCtx, "ValidPass12345", "short"); err == nil {
		t.Fatalf("expected password_invalid")
	}

	// MockUsers & MockLogin
	userProvider = "mock"
	mockList, err := svc.ListMockUsers()
	if err != nil || len(mockList.Items) != 1 {
		t.Fatalf("ListMockUsers failed: %+v %v", mockList, err)
	}
	if _, err := svc.MockLogin("u1"); err != nil {
		t.Fatalf("MockLogin failed: %v", err)
	}
	if _, err := svc.MockLogin("  "); err == nil {
		t.Fatalf("expected mock_user_not_found")
	}

	// Feishu authorize + callback validation errors
	authURL, err := svc.BuildFeishuAuthorizeURL("/home")
	if err != nil || !strings.Contains(authURL, "state=") {
		t.Fatalf("BuildFeishuAuthorizeURL failed: %q %v", authURL, err)
	}
	if _, err := svc.HandleFeishuCallback("", "st"); err == nil {
		t.Fatalf("expected invalid_oauth_callback")
	}
	if _, err := svc.HandleFeishuCallback("code123", "nonexistent-state"); err == nil {
		t.Fatalf("expected invalid_oauth_state")
	}
	// Disabled Feishu & mock
	propsDisabled := &config.AthenaProperties{Env: "development"}
	svcNoFeishu := NewAuthService(db, um, asm, orgSvc, nil, NewOAuthStateStore(nil, false), NewLoginRateLimiter(nil, false), hasher, propsDisabled)
	if _, err := svcNoFeishu.BuildFeishuAuthorizeURL("/"); err == nil {
		t.Fatalf("expected feishu_not_enabled")
	}
	if _, err := svcNoFeishu.HandleFeishuCallback("c", "s"); err == nil {
		t.Fatalf("expected feishu_not_enabled")
	}
	if _, err := svcNoFeishu.ListMockUsers(); err == nil {
		t.Fatalf("expected auth_mock_not_enabled")
	}
	if _, err := svcNoFeishu.MockLogin("u1"); err == nil {
		t.Fatalf("expected auth_mock_not_enabled")
	}
	userFound = false

	// BootstrapSuperAdmin (create & update existing)
	bsCreated, err := svc.BootstrapSuperAdmin("admin@corp.local", "SuperAdminPass123!", nil)
	if err != nil || !bsCreated.Created {
		t.Fatalf("BootstrapSuperAdmin create failed: %+v %v", bsCreated, err)
	}
	userFound = true
	userProvider = "local"
	bsUpdated, err := svc.BootstrapSuperAdmin("alice@corp.local", "SuperAdminPass123!", &newName)
	if err != nil || bsUpdated.Created {
		t.Fatalf("BootstrapSuperAdmin update failed: %+v %v", bsUpdated, err)
	}

	// PromoteAdmin
	if _, err := svc.PromoteAdmin("", ""); err == nil {
		t.Fatalf("expected email_or_user_id_required")
	}
	if promoted, err := svc.PromoteAdmin("", "u1"); err != nil || promoted.Role != secmodel.UserRoleSuperAdmin {
		t.Fatalf("PromoteAdmin by id failed: %+v %v", promoted, err)
	}
	if promoted, err := svc.PromoteAdmin("alice@corp.local", ""); err != nil || promoted.Role != secmodel.UserRoleSuperAdmin {
		t.Fatalf("PromoteAdmin by email failed: %+v %v", promoted, err)
	}

	// ToUserResponse with membership
	resp := svc.ToUserResponse(authCtx.User, &authmodel.UserOrgMembership{
		Departments:          []authmodel.UserDepartmentItem{{ID: "d1", Name: "Eng"}},
		ManagedDepartmentIDs: []string{"d1"},
	})
	if len(resp.Departments) != 1 || len(resp.ManagedDepartmentIDs) != 1 {
		t.Fatalf("ToUserResponse unexpected: %+v", resp)
	}

	// Helper edge cases
	if normalizeClientKey("") != "unknown" || len(normalizeClientKey(strings.Repeat("a", 200))) != 128 {
		t.Fatalf("normalizeClientKey unexpected")
	}
	if normalizeEmailKeyForLimit("") != "empty" || len(normalizeEmailKeyForLimit(strings.Repeat("a", 400))) != MaxEmailLength {
		t.Fatalf("normalizeEmailKeyForLimit unexpected")
	}
	if normalizeOptionalEmail("invalid") != "" || len([]rune(normalizeOptionalDisplayName(strings.Repeat("中", 100)))) != MaxDisplayNameLength {
		t.Fatalf("optional normalizers unexpected")
	}
}
