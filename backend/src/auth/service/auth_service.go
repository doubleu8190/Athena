package service

import (
	"crypto/rand"
	"encoding/base64"
	"strings"
	"time"
	"unicode"

	authentity "athena-golang/src/auth/entity"
	authrepository "athena-golang/src/auth/repository"
	authmodel "athena-golang/src/auth/model"
	"athena-golang/src/common"
	"athena-golang/src/config"
	orgclient "athena-golang/src/org/client"
	orgentity "athena-golang/src/org/entity"
	orgrepository "athena-golang/src/org/repository"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const (
	MinPasswordLength      = 12
	MaxPasswordLength      = 128
	MaxEmailLength         = 320
	MaxDisplayNameLength   = 80
	MaxTokenLength         = 512
	DefaultSessionSeconds  = 7 * 24 * 60 * 60
	RememberSessionSeconds = 30 * 24 * 60 * 60
	rateLimitWindow        = 15 * time.Minute
)

type FeishuCallbackResult struct {
	Issued   authmodel.IssuedAuthResult
	ReturnTo string
}

type BootstrapSuperAdminResult struct {
	User    secmodel.AuthUser
	Created bool
}

// AuthService 企业身份认证核心服务，实现 secmodel.Authenticator 接口。
type AuthService struct {
	db                *gorm.DB
	userRepository        *orgrepository.UserRepository
	authSessionRepository *authrepository.AuthSessionRepository
	orgService        *orgservice.OrgService
	feishuClient      *orgclient.FeishuClient
	oauthStateStore   *OAuthStateStore
	rateLimiter       *LoginRateLimiter
	passwordHasher    *crypto.Argon2PasswordHasher
	props             *config.AthenaProperties
}

func NewAuthService(
	db *gorm.DB,
	userRepository *orgrepository.UserRepository,
	authSessionRepository *authrepository.AuthSessionRepository,
	orgService *orgservice.OrgService,
	feishuClient *orgclient.FeishuClient,
	oauthStateStore *OAuthStateStore,
	rateLimiter *LoginRateLimiter,
	passwordHasher *crypto.Argon2PasswordHasher,
	props *config.AthenaProperties,
) *AuthService {
	return &AuthService{
		db:                db,
		userRepository:        userRepository,
		authSessionRepository: authSessionRepository,
		orgService:        orgService,
		feishuClient:      feishuClient,
		oauthStateStore:   oauthStateStore,
		rateLimiter:       rateLimiter,
		passwordHasher:    passwordHasher,
		props:             props,
	}
}

var _ secmodel.Authenticator = (*AuthService)(nil)

func (s *AuthService) IsFeishuEnabled() bool {
	return s.feishuClient != nil && s.feishuClient.IsEnabled()
}

func (s *AuthService) IsMockEnabled() bool {
	return s.props != nil && !s.props.IsProduction() && s.props.AuthMockEnabled
}

func (s *AuthService) GetProviders() authmodel.AuthProvidersResponse {
	return authmodel.AuthProvidersResponse{
		FeishuEnabled:     s.IsFeishuEnabled(),
		LocalLoginEnabled: true,
		MockEnabled:       s.IsMockEnabled(),
	}
}

func (s *AuthService) Authenticate(token string) (*secmodel.AuthContext, error) {
	if token == "" || len(token) > MaxTokenLength {
		return nil, nil
	}
	now := config.NowUTC()
	tokenHash := authmodel.SHA256Hex(token)
	session, err := s.authSessionRepository.SelectActiveByTokenHash(tokenHash, now)
	if err != nil || session == nil {
		return nil, err
	}
	user, err := s.userRepository.SelectActiveByID(session.UserID)
	if err != nil || user == nil {
		return nil, err
	}
	halfThreshold := now.Add(time.Duration(DefaultSessionSeconds/2) * time.Second)
	if session.ExpiresAt.Before(halfThreshold) {
		_ = s.authSessionRepository.ExtendExpiry(session.ID, now.Add(time.Duration(DefaultSessionSeconds)*time.Second))
	}
	return &secmodel.AuthContext{
		User:      toAuthUser(user),
		SessionID: session.ID,
	}, nil
}

func (s *AuthService) VerifyActiveSessionUser(userID, sessionID string) (*secmodel.AuthUser, error) {
	if userID == "" || sessionID == "" {
		return nil, nil
	}
	now := config.NowUTC()
	sess, err := s.authSessionRepository.SelectActiveByIDAndUser(sessionID, userID, now)
	if err != nil || sess == nil {
		return nil, err
	}
	user, err := s.userRepository.SelectActiveByID(userID)
	if err != nil || user == nil {
		return nil, err
	}
	u := toAuthUser(user)
	return &u, nil
}

func (s *AuthService) Login(email, password string, rememberMe bool, clientKey string) (*authmodel.IssuedAuthResult, error) {
	normClient := normalizeClientKey(clientKey)
	emailKey := normalizeEmailKeyForLimit(email)
	ipKey := "login:ip:" + normClient
	accountKey := "login:account:" + authmodel.SHA256Hex(emailKey)

	ok, err := s.rateLimiter.Consume(ipKey, 30, rateLimitWindow)
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, web.ErrTooManyRequests("rate_limited")
	}
	ok, err = s.rateLimiter.Consume(accountKey, 5, rateLimitWindow)
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, web.ErrTooManyRequests("rate_limited")
	}
	if password == "" || len(password) > MaxPasswordLength {
		return nil, web.ErrUnauthorized("invalid_credentials")
	}

	normalizedEmail, err := normalizeEmail(email)
	if err != nil {
		s.passwordHasher.VerifyPassword(password, s.passwordHasher.DummyHash())
		return nil, web.ErrUnauthorized("invalid_credentials")
	}
	user, err := s.userRepository.SelectByEmailNotDeleted(normalizedEmail)
	if err != nil {
		return nil, err
	}
	if user == nil || user.AuthProvider != "local" || user.PasswordHash == nil {
		s.passwordHasher.VerifyPassword(password, s.passwordHasher.DummyHash())
		return nil, web.ErrUnauthorized("invalid_credentials")
	}
	if !s.passwordHasher.VerifyPassword(password, *user.PasswordHash) || user.Status != "active" {
		return nil, web.ErrUnauthorized("invalid_credentials")
	}
	_ = s.rateLimiter.Reset(accountKey)
	ttl := DefaultSessionSeconds
	if rememberMe {
		ttl = RememberSessionSeconds
	}
	return s.issueSessionForUser(user, ttl)
}

func (s *AuthService) Logout(token string) error {
	if token == "" || len(token) > MaxTokenLength {
		return nil
	}
	_, err := s.authSessionRepository.RevokeByTokenHash(authmodel.SHA256Hex(token), config.NowUTC())
	return err
}

func (s *AuthService) BuildFeishuAuthorizeURL(returnTo string) (string, error) {
	if !s.IsFeishuEnabled() {
		return "", web.ErrConflict("feishu_not_enabled")
	}
	safeReturnTo, err := ValidateSafeReturnTo(returnTo)
	if err != nil {
		return "", err
	}
	state, err := s.oauthStateStore.Issue("feishu", safeReturnTo)
	if err != nil {
		return "", err
	}
	return s.feishuClient.BuildAuthorizeURL(state)
}

func (s *AuthService) HandleFeishuCallback(code, state string) (*FeishuCallbackResult, error) {
	if !s.IsFeishuEnabled() {
		return nil, web.ErrConflict("feishu_not_enabled")
	}
	if strings.TrimSpace(code) == "" || strings.TrimSpace(state) == "" {
		return nil, web.ErrBadRequest("invalid_oauth_callback")
	}
	payload, err := s.oauthStateStore.Consume(state, "feishu")
	if err != nil {
		return nil, err
	}
	if payload == nil {
		return nil, web.ErrBadRequest("invalid_oauth_state")
	}
	safeReturnTo, err := ValidateSafeReturnTo(payload.ReturnTo)
	if err != nil {
		return nil, err
	}
	identity, err := s.feishuClient.ExchangeCodeForUser(code)
	if err != nil {
		return nil, err
	}

	now := config.NowUTC()
	rawToken := generateSessionToken()
	tokenHash := authmodel.SHA256Hex(rawToken)
	expiresAt := now.Add(time.Duration(DefaultSessionSeconds) * time.Second)

	var syncedUser *orgentity.UserEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		asm := s.authSessionRepository.WithDB(tx)
		existing, err := findFeishuUserForUpdate(tx, identity.UnionID, identity.OpenID)
		if err != nil {
			return err
		}
		if existing != nil {
			if existing.Status != "active" || existing.DeletedTime != nil || existing.AuthProvider != "feishu" {
				_, _ = asm.RevokeAllByUserID(existing.ID, now)
				return nil
			}
			if identity.UnionID != "" {
				v := identity.UnionID
				existing.ExternalUnionID = &v
			}
			if identity.OpenID != "" {
				v := identity.OpenID
				existing.ExternalOpenID = &v
			}
			if safeName := normalizeOptionalDisplayName(identity.Name); safeName != "" {
				existing.DisplayName = &safeName
			}
			if safeEmail := normalizeOptionalEmail(identity.Email); safeEmail != "" {
				used, err := isEmailUsedByOther(tx, safeEmail, existing.ID)
				if err != nil {
					return err
				}
				if !used {
					existing.Email = &safeEmail
				}
			}
			if identity.AvatarURL != "" {
				v := identity.AvatarURL
				existing.AvatarURL = &v
			}
			if identity.EmployeeNo != "" {
				v := identity.EmployeeNo
				existing.EmployeeNo = &v
			}
			if identity.JobTitle != "" {
				v := identity.JobTitle
				existing.JobTitle = &v
			}
			existing.LastSyncedAt = &now
			existing.UpdatedAt = now
			if err := um.UpdateByID(existing); err != nil {
				return err
			}
			if err := insertSession(asm, existing.ID, tokenHash, now, expiresAt); err != nil {
				return err
			}
			syncedUser = existing
			return nil
		}

		var emailPtr *string
		if safeEmail := normalizeOptionalEmail(identity.Email); safeEmail != "" {
			used, err := isEmailUsedByOther(tx, safeEmail, "")
			if err != nil {
				return err
			}
			if !used {
				emailPtr = &safeEmail
			}
		}
		var namePtr *string
		if safeName := normalizeOptionalDisplayName(identity.Name); safeName != "" {
			namePtr = &safeName
		}
		created := &orgentity.UserEntity{
			ID:              common.NewID("usr"),
			Email:           emailPtr,
			DisplayName:     namePtr,
			Status:          "active",
			Role:            secmodel.UserRoleMember.Value(),
			AuthProvider:    "feishu",
			ExternalUnionID: strPtrOrNil(identity.UnionID),
			ExternalOpenID:  strPtrOrNil(identity.OpenID),
			EmployeeNo:      strPtrOrNil(identity.EmployeeNo),
			AvatarURL:       strPtrOrNil(identity.AvatarURL),
			JobTitle:        strPtrOrNil(identity.JobTitle),
			LastSyncedAt:    &now,
			CreatedAt:       now,
			UpdatedAt:       now,
		}
		if err := um.Insert(created); err != nil {
			return err
		}
		if err := insertSession(asm, created.ID, tokenHash, now, expiresAt); err != nil {
			return err
		}
		syncedUser = created
		return nil
	})
	if err != nil {
		return nil, err
	}
	if syncedUser == nil {
		return nil, web.ErrForbidden("user_disabled")
	}
	return &FeishuCallbackResult{
		Issued: authmodel.IssuedAuthResult{
			User:          toAuthUser(syncedUser),
			Token:         rawToken,
			ExpiresAt:     expiresAt,
			MaxAgeSeconds: DefaultSessionSeconds,
		},
		ReturnTo: safeReturnTo,
	}, nil
}

func (s *AuthService) GetMe(auth *secmodel.AuthContext) (*authmodel.UserResponse, error) {
	membership, err := s.orgService.GetUserOrgMembership(auth.User.ID)
	if err != nil {
		return nil, err
	}
	resp := s.ToUserResponse(auth.User, membership)
	return &resp, nil
}

func (s *AuthService) UpdateMe(auth *secmodel.AuthContext, displayName *string) (*authmodel.UserResponse, error) {
	normalizedName, err := normalizeDisplayName(displayName)
	if err != nil {
		return nil, err
	}
	verified, err := s.VerifyActiveSessionUser(auth.User.ID, auth.SessionID)
	if err != nil {
		return nil, err
	}
	if verified == nil {
		return nil, web.ErrUnauthorized("not_authenticated")
	}
	var updated *orgentity.UserEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		user, err := um.SelectByIDForUpdate(auth.User.ID)
		if err != nil {
			return err
		}
		if user == nil || user.Status != "active" {
			return web.ErrUnauthorized("not_authenticated")
		}
		user.DisplayName = normalizedName
		user.UpdatedAt = config.NowUTC()
		if err := um.UpdateByID(user); err != nil {
			return err
		}
		updated = user
		return nil
	})
	if err != nil {
		return nil, err
	}
	membership, err := s.orgService.GetUserOrgMembership(updated.ID)
	if err != nil {
		return nil, err
	}
	resp := s.ToUserResponse(toAuthUser(updated), membership)
	return &resp, nil
}

func (s *AuthService) ChangePassword(auth *secmodel.AuthContext, currentPassword, newPassword string) error {
	return s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		asm := s.authSessionRepository.WithDB(tx)
		user, err := um.SelectByIDForUpdate(auth.User.ID)
		if err != nil {
			return err
		}
		if user == nil || user.Status != "active" {
			return web.ErrUnauthorized("not_authenticated")
		}
		if user.AuthProvider != "local" || user.PasswordHash == nil {
			return web.ErrBadRequest("password_change_not_supported")
		}
		rlKey := "change_password:user:" + user.ID
		allowed, err := s.rateLimiter.Consume(rlKey, 5, rateLimitWindow)
		if err != nil {
			return err
		}
		if !allowed {
			return web.ErrTooManyRequests("rate_limited")
		}
		if currentPassword == "" || len(currentPassword) > MaxPasswordLength || !s.passwordHasher.VerifyPassword(currentPassword, *user.PasswordHash) {
			return web.ErrBadRequest("current_password_invalid")
		}
		if err := validatePassword(newPassword); err != nil {
			return err
		}
		hash, err := s.passwordHasher.HashPassword(newPassword)
		if err != nil {
			return err
		}
		now := config.NowUTC()
		user.PasswordHash = &hash
		user.UpdatedAt = now
		if err := um.UpdateByID(user); err != nil {
			return err
		}
		if _, err := asm.RevokeOtherSessions(user.ID, auth.SessionID, now); err != nil {
			return err
		}
		_ = s.rateLimiter.Reset(rlKey)
		return nil
	})
}

func (s *AuthService) ListMockUsers() (*authmodel.MockUserListResponse, error) {
	if !s.IsMockEnabled() {
		return nil, web.ErrConflict("auth_mock_not_enabled")
	}
	users, err := s.orgService.ListActiveMockUsers()
	if err != nil {
		return nil, err
	}
	items := make([]authmodel.MockUserResponse, 0, len(users))
	for _, u := range users {
		items = append(items, authmodel.MockUserResponse{
			ID:                   u.ID,
			DisplayName:          u.DisplayName,
			Email:                u.Email,
			Role:                 u.Role,
			EmployeeNo:           u.EmployeeNo,
			JobTitle:             u.JobTitle,
			AvatarURL:            u.AvatarURL,
			Departments:          u.Departments,
			ManagedDepartmentIDs: u.ManagedDepartmentIDs,
		})
	}
	return &authmodel.MockUserListResponse{Items: items}, nil
}

func (s *AuthService) MockLogin(userID string) (*authmodel.IssuedAuthResult, error) {
	if !s.IsMockEnabled() {
		return nil, web.ErrConflict("auth_mock_not_enabled")
	}
	cleaned := strings.TrimSpace(userID)
	if cleaned == "" {
		return nil, web.ErrNotFound("mock_user_not_found")
	}
	user, err := s.userRepository.SelectByID(cleaned)
	if err != nil {
		return nil, err
	}
	if user == nil || user.AuthProvider != "mock" || user.DeletedTime != nil {
		return nil, web.ErrNotFound("mock_user_not_found")
	}
	if user.Status != "active" {
		return nil, web.ErrUnauthorized("invalid_credentials")
	}
	return s.issueSessionForUser(user, DefaultSessionSeconds)
}

func (s *AuthService) BootstrapSuperAdmin(email, password string, displayName *string) (*BootstrapSuperAdminResult, error) {
	normalizedEmail, err := normalizeEmail(email)
	if err != nil {
		return nil, err
	}
	if err := validatePassword(password); err != nil {
		return nil, err
	}
	normName, err := normalizeDisplayName(displayName)
	if err != nil {
		return nil, err
	}
	passwordHash, err := s.passwordHasher.HashPassword(password)
	if err != nil {
		return nil, err
	}
	now := config.NowUTC()
	var result *BootstrapSuperAdminResult
	err = s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		asm := s.authSessionRepository.WithDB(tx)
		existing, err := um.SelectByEmailNotDeletedForUpdate(normalizedEmail)
		if err != nil {
			return err
		}
		if existing != nil {
			if existing.AuthProvider != "local" {
				return web.ErrConflict("admin_promotion_unavailable")
			}
			existing.PasswordHash = &passwordHash
			existing.Role = secmodel.UserRoleSuperAdmin.Value()
			existing.Status = "active"
			if normName != nil {
				existing.DisplayName = normName
			} else if existing.DisplayName == nil || strings.TrimSpace(*existing.DisplayName) == "" {
				def := "Super Admin"
				existing.DisplayName = &def
			}
			existing.UpdatedAt = now
			if err := um.UpdateByID(existing); err != nil {
				return err
			}
			if _, err := asm.RevokeAllByUserID(existing.ID, now); err != nil {
				return err
			}
			result = &BootstrapSuperAdminResult{User: toAuthUser(existing), Created: false}
			return nil
		}
		name := "Super Admin"
		if normName != nil {
			name = *normName
		}
		created := &orgentity.UserEntity{
			ID:           common.NewID("usr"),
			Email:        &normalizedEmail,
			PasswordHash: &passwordHash,
			DisplayName:  &name,
			Status:       "active",
			Role:         secmodel.UserRoleSuperAdmin.Value(),
			AuthProvider: "local",
			CreatedAt:    now,
			UpdatedAt:    now,
		}
		if err := um.Insert(created); err != nil {
			return err
		}
		result = &BootstrapSuperAdminResult{User: toAuthUser(created), Created: true}
		return nil
	})
	return result, err
}

func (s *AuthService) PromoteAdmin(email, userID string) (*secmodel.AuthUser, error) {
	trimmedUserID := strings.TrimSpace(userID)
	trimmedEmail := strings.TrimSpace(email)
	if trimmedUserID == "" && trimmedEmail == "" {
		return nil, web.ErrUnprocessable("email_or_user_id_required")
	}
	var promoted secmodel.AuthUser
	err := s.db.Transaction(func(tx *gorm.DB) error {
		um := s.userRepository.WithDB(tx)
		var user *orgentity.UserEntity
		var err error
		if trimmedUserID != "" {
			user, err = um.SelectByIDForUpdate(trimmedUserID)
		} else {
			normEmail, nErr := normalizeEmail(trimmedEmail)
			if nErr != nil {
				return web.ErrConflict("admin_promotion_unavailable")
			}
			user, err = um.SelectByEmailNotDeletedForUpdate(normEmail)
		}
		if err != nil {
			return err
		}
		if user == nil || user.Status != "active" {
			return web.ErrConflict("admin_promotion_unavailable")
		}
		user.Role = secmodel.UserRoleSuperAdmin.Value()
		user.UpdatedAt = config.NowUTC()
		if err := um.UpdateByID(user); err != nil {
			return err
		}
		promoted = toAuthUser(user)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &promoted, nil
}

func (s *AuthService) ToUserResponse(user secmodel.AuthUser, membership *authmodel.UserOrgMembership) authmodel.UserResponse {
	var emailPtr *string
	if user.Email != "" {
		e := user.Email
		emailPtr = &e
	}
	var namePtr *string
	if user.DisplayName != "" {
		n := user.DisplayName
		namePtr = &n
	}
	depts := []authmodel.UserDepartmentItem{}
	managed := []string{}
	if membership != nil {
		if membership.Departments != nil {
			depts = membership.Departments
		}
		if membership.ManagedDepartmentIDs != nil {
			managed = membership.ManagedDepartmentIDs
		}
	}
	return authmodel.UserResponse{
		ID:                   user.ID,
		Email:                emailPtr,
		DisplayName:          namePtr,
		CreatedAt:            user.CreatedAt,
		Role:                 user.Role,
		AuthProvider:         user.AuthProvider,
		JobTitle:             user.JobTitle,
		AvatarURL:            user.AvatarURL,
		Departments:          depts,
		ManagedDepartmentIDs: managed,
	}
}

func (s *AuthService) issueSessionForUser(user *orgentity.UserEntity, ttlSeconds int) (*authmodel.IssuedAuthResult, error) {
	now := config.NowUTC()
	rawToken := generateSessionToken()
	tokenHash := authmodel.SHA256Hex(rawToken)
	expiresAt := now.Add(time.Duration(ttlSeconds) * time.Second)
	if err := insertSession(s.authSessionRepository, user.ID, tokenHash, now, expiresAt); err != nil {
		return nil, err
	}
	return &authmodel.IssuedAuthResult{
		User:          toAuthUser(user),
		Token:         rawToken,
		ExpiresAt:     expiresAt,
		MaxAgeSeconds: ttlSeconds,
	}, nil
}

func insertSession(m *authrepository.AuthSessionRepository, userID, tokenHash string, now, expiresAt time.Time) error {
	return m.Insert(&authentity.AuthSessionEntity{
		ID:        common.NewID("ses"),
		UserID:    userID,
		TokenHash: tokenHash,
		ExpiresAt: expiresAt,
		CreatedAt: now,
	})
}

func findFeishuUserForUpdate(tx *gorm.DB, unionID, openID string) (*orgentity.UserEntity, error) {
	var row orgentity.UserEntity
	if unionID != "" {
		err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("external_union_id = ?", unionID).
			Order("created_at ASC").
			First(&row).Error
		if err == nil {
			return &row, nil
		}
		if err != gorm.ErrRecordNotFound {
			return nil, err
		}
	}
	if openID != "" {
		err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("external_open_id = ?", openID).
			Order("created_at ASC").
			First(&row).Error
		if err == nil {
			return &row, nil
		}
		if err != gorm.ErrRecordNotFound {
			return nil, err
		}
	}
	return nil, nil
}

func isEmailUsedByOther(tx *gorm.DB, email, excludeUserID string) (bool, error) {
	q := tx.Model(&orgentity.UserEntity{}).Where("email = ? AND deleted_time IS NULL", email)
	if excludeUserID != "" {
		q = q.Where("id != ?", excludeUserID)
	}
	var count int64
	err := q.Count(&count).Error
	return count > 0, err
}

func generateSessionToken() string {
	buf := make([]byte, 32)
	_, _ = rand.Read(buf)
	return base64.RawURLEncoding.EncodeToString(buf)
}

func toAuthUser(u *orgentity.UserEntity) secmodel.AuthUser {
	email := ""
	if u.Email != nil {
		email = *u.Email
	}
	displayName := ""
	if u.DisplayName != nil {
		displayName = *u.DisplayName
	}
	return secmodel.AuthUser{
		ID:           u.ID,
		Email:        email,
		DisplayName:  displayName,
		Status:       u.Status,
		Role:         secmodel.UserRole(u.Role),
		AuthProvider: u.AuthProvider,
		AvatarURL:    u.AvatarURL,
		JobTitle:     u.JobTitle,
		CreatedAt:    u.CreatedAt,
		UpdatedAt:    u.UpdatedAt,
	}
}

func normalizeEmail(email string) (string, error) {
	c := strings.ToLower(strings.TrimSpace(email))
	if c == "" || len(c) > MaxEmailLength || !strings.Contains(c, "@") {
		return "", web.ErrUnprocessable("invalid_email")
	}
	return c, nil
}

func normalizeOptionalEmail(email string) string {
	c := strings.ToLower(strings.TrimSpace(email))
	if c == "" || len(c) > MaxEmailLength || !strings.Contains(c, "@") {
		return ""
	}
	return c
}

func normalizeEmailKeyForLimit(email string) string {
	c := strings.ToLower(strings.TrimSpace(email))
	if c == "" {
		return "empty"
	}
	if len(c) > MaxEmailLength {
		return c[:MaxEmailLength]
	}
	return c
}

func validatePassword(password string) error {
	if len(password) < MinPasswordLength || len(password) > MaxPasswordLength {
		return web.ErrUnprocessable("password_invalid")
	}
	return nil
}

func normalizeDisplayName(displayName *string) (*string, error) {
	if displayName == nil {
		return nil, nil
	}
	norm := strings.TrimSpace(*displayName)
	if norm == "" {
		return nil, nil
	}
	if len([]rune(norm)) > MaxDisplayNameLength {
		return nil, web.ErrUnprocessable("display_name_invalid")
	}
	for _, r := range norm {
		if unicode.IsControl(r) {
			return nil, web.ErrUnprocessable("display_name_invalid")
		}
	}
	return &norm, nil
}

func normalizeOptionalDisplayName(displayName string) string {
	var sb strings.Builder
	for _, r := range displayName {
		if !unicode.IsControl(r) {
			sb.WriteRune(r)
		}
	}
	s := strings.TrimSpace(sb.String())
	if runes := []rune(s); len(runes) > MaxDisplayNameLength {
		return string(runes[:MaxDisplayNameLength])
	}
	return s
}

func normalizeClientKey(clientKey string) string {
	s := strings.TrimSpace(clientKey)
	if s == "" {
		return "unknown"
	}
	if len(s) > 128 {
		return s[:128]
	}
	return s
}

func strPtrOrNil(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}
