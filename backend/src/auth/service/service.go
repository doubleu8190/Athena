package auth

import (
	authentity "athena-golang/src/auth/entity"
	orgentity "athena-golang/src/org/entity"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/http"
	"net/mail"
	"strings"
	"time"
	"unicode"

	"gorm.io/gorm"

	"athena-golang/src/common"
	"athena-golang/src/org/client"
	"athena-golang/src/security/crypto"
)

const (
	DefaultSessionSeconds  = 7 * 24 * 60 * 60
	RememberSessionSeconds = 30 * 24 * 60 * 60
	MinPasswordLength      = 12
	MaxPasswordLength      = 128
	MaxEmailLength         = 320
	MaxDisplayNameLength   = 80
	MaxTokenLength         = 512
)

// AuthContext 一次已通过服务端验证的登录上下文。
type AuthContext struct {
	User      orgentity.User
	SessionID string
}

// IssuedAuthResult 登录成功后返回的用户与明文会话 Token 信息。
type IssuedAuthResult struct {
	User          orgentity.User
	Token         string
	ExpiresAt     time.Time
	MaxAgeSeconds int
}

// UserDepartmentItem 用户所属部门摘要。
type UserDepartmentItem struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Path      string `json:"path"`
	IsPrimary bool   `json:"is_primary"`
}

// UserMembership 用户所属部门与管辖部门 ID 列表。
type UserMembership struct {
	Departments          []UserDepartmentItem
	ManagedDepartmentIDs []string
}

// MockUserItem 非生产 Mock 登录账号投影。
type MockUserItem struct {
	User                 orgentity.User
	Departments          []UserDepartmentItem
	ManagedDepartmentIDs []string
}

// AuthService 企业身份认证与会话管理服务。
type AuthService struct {
	db            *gorm.DB
	hasher        *security.Argon2PasswordHasher
	limiter       RateLimiter
	stateStore    OAuthStateStore
	feishuClient  *feishu.Client
	feishuEnabled bool
	mockEnabled   bool
}

// NewAuthService 创建认证服务。
func NewAuthService(
	db *gorm.DB,
	hasher *security.Argon2PasswordHasher,
	limiter RateLimiter,
	stateStore OAuthStateStore,
	feishuClient *feishu.Client,
	feishuEnabled bool,
	mockEnabled bool,
) *AuthService {
	if hasher == nil {
		hasher = security.NewArgon2PasswordHasher()
	}
	return &AuthService{
		db:            db,
		hasher:        hasher,
		limiter:       limiter,
		stateStore:    stateStore,
		feishuClient:  feishuClient,
		feishuEnabled: feishuEnabled,
		mockEnabled:   mockEnabled,
	}
}

func (s *AuthService) FeishuEnabled() bool { return s.feishuEnabled }
func (s *AuthService) MockEnabled() bool   { return s.mockEnabled }

// HashSessionToken 使用 SHA-256 计算会话 Token 的持久化摘要（与 Python sha256().hexdigest() 一致）。
func HashSessionToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func generateSessionToken() (string, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

func normalizeEmail(raw string) (string, error) {
	candidate := strings.TrimSpace(raw)
	if candidate == "" || len(candidate) > MaxEmailLength {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "invalid_email")
	}
	addr, err := mail.ParseAddress(candidate)
	if err != nil || addr.Address == "" || addr.Address != candidate {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "invalid_email")
	}
	parts := strings.SplitN(candidate, "@", 2)
	if len(parts) != 2 || parts[0] == "" || !strings.Contains(parts[1], ".") {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "invalid_email")
	}
	return strings.ToLower(candidate), nil
}

func validatePassword(password string) error {
	if len(password) < MinPasswordLength || len(password) > MaxPasswordLength {
		return common.NewDomainError(http.StatusUnprocessableEntity, "password_invalid")
	}
	return nil
}

func normalizeDisplayName(raw *string) (*string, error) {
	if raw == nil {
		return nil, nil
	}
	trimmed := strings.TrimSpace(*raw)
	if trimmed == "" {
		return nil, nil
	}
	if len([]rune(trimmed)) > MaxDisplayNameLength {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "display_name_invalid")
	}
	for _, r := range trimmed {
		if unicode.IsControl(r) {
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "display_name_invalid")
		}
	}
	return &trimmed, nil
}

// Authenticate 根据明文 Cookie Token 实时验证会话与用户有效性。
func (s *AuthService) Authenticate(ctx context.Context, token string) (*AuthContext, error) {
	if s.db == nil || token == "" || len(token) > MaxTokenLength {
		return nil, nil
	}
	tokenHash := HashSessionToken(token)
	now := common.NowUTC()

	var sess authentity.AuthSession
	err := s.db.WithContext(ctx).
		Where("token_hash = ? AND revoked_time IS NULL AND expires_at > ?", tokenHash, now).
		First(&sess).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, nil
		}
		return nil, err
	}

	var user orgentity.User
	err = s.db.WithContext(ctx).
		Where("id = ? AND deleted_time IS NULL", sess.UserID).
		First(&user).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, nil
		}
		return nil, err
	}
	if user.Status != "active" {
		return nil, nil
	}
	return &AuthContext{User: user, SessionID: sess.ID}, nil
}

// Login 本地应急账号邮箱密码登录。
func (s *AuthService) Login(ctx context.Context, email, password string, rememberMe bool, clientKey string) (*IssuedAuthResult, error) {
	if s.limiter != nil {
		allowed, err := s.limiter.Consume(ctx, "login:"+clientKey)
		if err != nil {
			return nil, err
		}
		if !allowed {
			return nil, common.NewDomainError(http.StatusTooManyRequests, "rate_limited")
		}
	}

	normEmail, err := normalizeEmail(email)
	if err != nil {
		return nil, common.NewDomainError(http.StatusUnauthorized, "invalid_credentials")
	}
	if password == "" || len(password) > MaxPasswordLength {
		return nil, common.NewDomainError(http.StatusUnauthorized, "invalid_credentials")
	}

	var user orgentity.User
	err = s.db.WithContext(ctx).
		Where("LOWER(email) = ? AND deleted_time IS NULL", normEmail).
		First(&user).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			// 执行常量开销的 dummy 哈希校验以防止邮箱枚举时序侧信道。
			_ = s.hasher.VerifyPassword(password, s.hasher.DummyHash())
			return nil, common.NewDomainError(http.StatusUnauthorized, "invalid_credentials")
		}
		return nil, err
	}

	if user.AuthProvider != "local" || user.PasswordHash == nil {
		_ = s.hasher.VerifyPassword(password, s.hasher.DummyHash())
		return nil, common.NewDomainError(http.StatusUnauthorized, "invalid_credentials")
	}
	if !s.hasher.VerifyPassword(password, *user.PasswordHash) {
		return nil, common.NewDomainError(http.StatusUnauthorized, "invalid_credentials")
	}
	if user.Status != "active" {
		return nil, common.NewDomainError(http.StatusForbidden, "user_disabled")
	}

	if s.limiter != nil {
		_ = s.limiter.Reset(ctx, "login:"+clientKey)
	}
	return s.issueSession(ctx, user, rememberMe)
}

func (s *AuthService) issueSession(ctx context.Context, user orgentity.User, rememberMe bool) (*IssuedAuthResult, error) {
	token, err := generateSessionToken()
	if err != nil {
		return nil, err
	}
	maxAge := DefaultSessionSeconds
	if rememberMe {
		maxAge = RememberSessionSeconds
	}
	now := common.NowUTC()
	expiresAt := now.Add(time.Duration(maxAge) * time.Second)
	sess := authentity.AuthSession{
		ID:        common.NewID("ses"),
		UserID:    user.ID,
		TokenHash: HashSessionToken(token),
		ExpiresAt: expiresAt,
		CreatedAt: now,
	}
	if err := s.db.WithContext(ctx).Create(&sess).Error; err != nil {
		return nil, err
	}
	return &IssuedAuthResult{
		User:          user,
		Token:         token,
		ExpiresAt:     expiresAt,
		MaxAgeSeconds: maxAge,
	}, nil
}

// Logout 撤销当前 Cookie 对应的服务端会话。
func (s *AuthService) Logout(ctx context.Context, token string) error {
	if s.db == nil || token == "" || len(token) > MaxTokenLength {
		return nil
	}
	now := common.NowUTC()
	return s.db.WithContext(ctx).
		Model(&authentity.AuthSession{}).
		Where("token_hash = ? AND revoked_time IS NULL", HashSessionToken(token)).
		Update("revoked_time", now).Error
}

// StartFeishuAuthorize 签发一次性 OAuth state 并返回飞书授权跳转 URL。
func (s *AuthService) StartFeishuAuthorize(ctx context.Context, returnTo string) (string, error) {
	if !s.feishuEnabled || s.feishuClient == nil {
		return "", common.NewDomainError(http.StatusConflict, "feishu_not_enabled")
	}
	state, err := s.stateStore.Issue(ctx, "feishu", returnTo)
	if err != nil {
		return "", err
	}
	return s.feishuClient.BuildAuthorizeURL(state), nil
}

// CompleteFeishuCallback 原子消费 state、换取飞书用户身份、同步本地记录并签发会话。
func (s *AuthService) CompleteFeishuCallback(ctx context.Context, code, state string) (*IssuedAuthResult, string, error) {
	if !s.feishuEnabled || s.feishuClient == nil {
		return nil, "", common.NewDomainError(http.StatusConflict, "feishu_not_enabled")
	}
	payload, err := s.stateStore.Consume(ctx, state, "feishu")
	if err != nil {
		return nil, "", err
	}
	if payload == nil {
		return nil, "", common.NewDomainError(http.StatusBadRequest, "invalid_oauth_state")
	}
	ident, err := s.feishuClient.ExchangeCodeForUser(ctx, code)
	if err != nil {
		return nil, "", common.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	if ident.UnionID == "" && ident.OpenID == "" {
		return nil, "", common.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}

	user, err := s.upsertFeishuUser(ctx, ident)
	if err != nil {
		return nil, "", err
	}
	if user.Status != "active" {
		return nil, "", common.NewDomainError(http.StatusForbidden, "user_disabled")
	}
	issued, err := s.issueSession(ctx, *user, false)
	if err != nil {
		return nil, "", err
	}
	return issued, payload.ReturnTo, nil
}

func (s *AuthService) upsertFeishuUser(ctx context.Context, ident *feishu.UserIdentity) (*orgentity.User, error) {
	now := common.NowUTC()
	var user orgentity.User
	query := s.db.WithContext(ctx).Where("auth_provider = 'feishu' AND deleted_time IS NULL")
	if ident.UnionID != "" {
		query = query.Where("external_union_id = ?", ident.UnionID)
	} else {
		query = query.Where("external_open_id = ?", ident.OpenID)
	}
	err := query.First(&user).Error
	if err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, err
	}

	strPtr := func(v string) *string {
		if v == "" {
			return nil
		}
		return &v
	}

	if errors.Is(err, gorm.ErrRecordNotFound) {
		var emailPtr *string
		if ident.Email != "" {
			if norm, e := normalizeEmail(ident.Email); e == nil {
				emailPtr = &norm
			}
		}
		user = orgentity.User{
			ID:              common.NewID("usr"),
			Email:           emailPtr,
			DisplayName:     strPtr(ident.Name),
			Status:          "active",
			Role:            "member",
			AuthProvider:    "feishu",
			ExternalUnionID: strPtr(ident.UnionID),
			ExternalOpenID:  strPtr(ident.OpenID),
			EmployeeNo:      strPtr(ident.EmployeeNo),
			AvatarURL:       strPtr(ident.AvatarURL),
			JobTitle:        strPtr(ident.JobTitle),
			LastSyncedAt:    &now,
			CreatedAt:       now,
			UpdatedAt:       now,
		}
		if err := s.db.WithContext(ctx).Create(&user).Error; err != nil {
			return nil, err
		}
		return &user, nil
	}

	updates := map[string]any{
		"updated_at":     now,
		"last_synced_at": now,
	}
	if ident.Name != "" {
		updates["display_name"] = ident.Name
	}
	if ident.OpenID != "" {
		updates["external_open_id"] = ident.OpenID
	}
	if ident.UnionID != "" {
		updates["external_union_id"] = ident.UnionID
	}
	if ident.AvatarURL != "" {
		updates["avatar_url"] = ident.AvatarURL
	}
	if ident.EmployeeNo != "" {
		updates["employee_no"] = ident.EmployeeNo
	}
	if ident.JobTitle != "" {
		updates["job_title"] = ident.JobTitle
	}
	if err := s.db.WithContext(ctx).Model(&user).Updates(updates).Error; err != nil {
		return nil, err
	}
	if err := s.db.WithContext(ctx).First(&user, "id = ?", user.ID).Error; err != nil {
		return nil, err
	}
	return &user, nil
}

// UpdateDisplayName 更新当前登录用户显示名。
func (s *AuthService) UpdateDisplayName(ctx context.Context, authCtx AuthContext, displayName *string) (*orgentity.User, error) {
	norm, err := normalizeDisplayName(displayName)
	if err != nil {
		return nil, err
	}
	now := common.NowUTC()
	if err := s.db.WithContext(ctx).
		Model(&orgentity.User{}).
		Where("id = ? AND deleted_time IS NULL", authCtx.User.ID).
		Updates(map[string]any{
			"display_name": norm,
			"updated_at":   now,
		}).Error; err != nil {
		return nil, err
	}
	var updated orgentity.User
	if err := s.db.WithContext(ctx).First(&updated, "id = ?", authCtx.User.ID).Error; err != nil {
		return nil, err
	}
	return &updated, nil
}

// ChangePassword 仅允许本地密码账号修改密码，并撤销其他设备活跃会话。
func (s *AuthService) ChangePassword(ctx context.Context, authCtx AuthContext, currentPassword, newPassword string) error {
	if authCtx.User.AuthProvider != "local" || authCtx.User.PasswordHash == nil {
		return common.NewDomainError(http.StatusBadRequest, "password_change_not_supported")
	}
	if !s.hasher.VerifyPassword(currentPassword, *authCtx.User.PasswordHash) {
		return common.NewDomainError(http.StatusBadRequest, "current_password_invalid")
	}
	if err := validatePassword(newPassword); err != nil {
		return err
	}
	newHash, err := s.hasher.HashPassword(newPassword)
	if err != nil {
		return err
	}
	now := common.NowUTC()
	return s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Model(&orgentity.User{}).
			Where("id = ?", authCtx.User.ID).
			Updates(map[string]any{
				"password_hash": newHash,
				"updated_at":    now,
			}).Error; err != nil {
			return err
		}
		return tx.Model(&authentity.AuthSession{}).
			Where("user_id = ? AND id <> ? AND revoked_time IS NULL", authCtx.User.ID, authCtx.SessionID).
			Update("revoked_time", now).Error
	})
}

// ListMockUsers 返回非生产环境可用的 Mock 多角色测试账号清单。
func (s *AuthService) ListMockUsers(ctx context.Context) ([]MockUserItem, error) {
	if !s.mockEnabled {
		return nil, common.NewDomainError(http.StatusNotFound, "not_found")
	}
	var users []orgentity.User
	if err := s.db.WithContext(ctx).
		Where("auth_provider = 'mock' AND status = 'active' AND deleted_time IS NULL").
		Order("employee_no ASC, id ASC").
		Find(&users).Error; err != nil {
		return nil, err
	}
	out := make([]MockUserItem, 0, len(users))
	for _, u := range users {
		mem, err := s.GetUserMembership(ctx, u.ID)
		if err != nil {
			return nil, err
		}
		out = append(out, MockUserItem{
			User:                 u,
			Departments:          mem.Departments,
			ManagedDepartmentIDs: mem.ManagedDepartmentIDs,
		})
	}
	return out, nil
}

// LoginMockUser 校验目标为活跃 Mock 账号后签发真实服务端会话。
func (s *AuthService) LoginMockUser(ctx context.Context, userID string) (*IssuedAuthResult, error) {
	if !s.mockEnabled {
		return nil, common.NewDomainError(http.StatusNotFound, "not_found")
	}
	var user orgentity.User
	err := s.db.WithContext(ctx).
		Where("id = ? AND auth_provider = 'mock' AND status = 'active' AND deleted_time IS NULL", strings.TrimSpace(userID)).
		First(&user).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "mock_user_not_found")
		}
		return nil, err
	}
	return s.issueSession(ctx, user, false)
}

// GetUserMembership 读取用户的直属活跃部门与已授权管辖部门 ID 列表。
func (s *AuthService) GetUserMembership(ctx context.Context, userID string) (*UserMembership, error) {
	var depts []struct {
		ID        string `gorm:"column:id"`
		Name      string `gorm:"column:name"`
		Path      string `gorm:"column:path"`
		IsPrimary bool   `gorm:"column:is_primary"`
	}
	if err := s.db.WithContext(ctx).
		Table("departments").
		Select("departments.id", "departments.name", "departments.path", "user_departments.is_primary").
		Joins("JOIN user_departments ON user_departments.department_id = departments.id").
		Where("user_departments.user_id = ? AND departments.status = 'active'", userID).
		Order("user_departments.is_primary DESC, departments.order_index ASC, departments.id ASC").
		Find(&depts).Error; err != nil {
		return nil, err
	}
	deptItems := make([]UserDepartmentItem, 0, len(depts))
	for _, d := range depts {
		deptItems = append(deptItems, UserDepartmentItem{
			ID:        d.ID,
			Name:      d.Name,
			Path:      d.Path,
			IsPrimary: d.IsPrimary,
		})
	}

	var managedIDs []string
	if err := s.db.WithContext(ctx).
		Table("dept_admin_scopes").
		Joins("JOIN departments ON departments.id = dept_admin_scopes.department_id").
		Where("dept_admin_scopes.user_id = ? AND departments.status = 'active'", userID).
		Order("departments.path ASC").
		Pluck("dept_admin_scopes.department_id", &managedIDs).Error; err != nil {
		return nil, err
	}
	if managedIDs == nil {
		managedIDs = []string{}
	}
	return &UserMembership{
		Departments:          deptItems,
		ManagedDepartmentIDs: managedIDs,
	}, nil
}

// BootstrapSuperAdmin 幂等创建或重置本地应急超级管理员账号（供运维 CLI 使用）。
func (s *AuthService) BootstrapSuperAdmin(ctx context.Context, email, password, displayName string) (*orgentity.User, error) {
	normEmail, err := normalizeEmail(email)
	if err != nil {
		return nil, err
	}
	if err := validatePassword(password); err != nil {
		return nil, err
	}
	pwHash, err := s.hasher.HashPassword(password)
	if err != nil {
		return nil, err
	}
	var dnPtr *string
	if strings.TrimSpace(displayName) != "" {
		dnPtr, err = normalizeDisplayName(&displayName)
		if err != nil {
			return nil, err
		}
	}

	now := common.NowUTC()
	var user orgentity.User
	err = s.db.WithContext(ctx).
		Where("LOWER(email) = ? AND deleted_time IS NULL", normEmail).
		First(&user).Error
	if err != nil && !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, err
	}
	if errors.Is(err, gorm.ErrRecordNotFound) {
		user = orgentity.User{
			ID:           common.NewID("usr"),
			Email:        &normEmail,
			PasswordHash: &pwHash,
			DisplayName:  dnPtr,
			Status:       "active",
			Role:         "super_admin",
			AuthProvider: "local",
			CreatedAt:    now,
			UpdatedAt:    now,
		}
		if err := s.db.WithContext(ctx).Create(&user).Error; err != nil {
			return nil, err
		}
		return &user, nil
	}

	updates := map[string]any{
		"password_hash": pwHash,
		"status":        "active",
		"role":          "super_admin",
		"auth_provider": "local",
		"updated_at":    now,
	}
	if dnPtr != nil {
		updates["display_name"] = *dnPtr
	}
	if err := s.db.WithContext(ctx).Model(&user).Updates(updates).Error; err != nil {
		return nil, err
	}
	if err := s.db.WithContext(ctx).First(&user, "id = ?", user.ID).Error; err != nil {
		return nil, err
	}
	return &user, nil
}

// PromoteAdmin 将指定邮箱的活跃账号提升为 super_admin（供运维 CLI 使用）。
func (s *AuthService) PromoteAdmin(ctx context.Context, email string) (*orgentity.User, error) {
	normEmail, err := normalizeEmail(email)
	if err != nil {
		return nil, err
	}
	var user orgentity.User
	if err := s.db.WithContext(ctx).
		Where("LOWER(email) = ? AND deleted_time IS NULL", normEmail).
		First(&user).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "user_not_found")
		}
		return nil, err
	}
	if user.Status != "active" {
		return nil, common.NewDomainError(http.StatusConflict, "user_disabled")
	}
	now := common.NowUTC()
	if err := s.db.WithContext(ctx).Model(&user).Updates(map[string]any{
		"role":       "super_admin",
		"updated_at": now,
	}).Error; err != nil {
		return nil, err
	}
	user.Role = "super_admin"
	user.UpdatedAt = now
	return &user, nil
}
