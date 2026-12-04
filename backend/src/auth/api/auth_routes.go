package api

import (
	orgentity "athena-golang/src/org/entity"
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
)

// AuthCookieConfig 认证 Cookie 部署配置。
type AuthCookieConfig struct {
	Name   string
	Secure bool
}

type loginRequest struct {
	Email      string `json:"email" binding:"required"`
	Password   string `json:"password" binding:"required"`
	RememberMe bool   `json:"remember_me"`
}

type changePasswordRequest struct {
	CurrentPassword string `json:"current_password" binding:"required"`
	NewPassword     string `json:"new_password" binding:"required"`
}

type updateCurrentUserRequest struct {
	DisplayName *string `json:"display_name"`
}

type mockLoginRequest struct {
	UserID string `json:"user_id" binding:"required,min=1,max=128"`
}

type userResponse struct {
	ID                   string                    `json:"id"`
	Email                *string                   `json:"email"`
	DisplayName          *string                   `json:"display_name"`
	CreatedAt            time.Time                 `json:"created_at"`
	Role                 string                    `json:"role"`
	AuthProvider         string                    `json:"auth_provider"`
	EmployeeNo           *string                   `json:"employee_no"`
	JobTitle             *string                   `json:"job_title"`
	AvatarURL            *string                   `json:"avatar_url"`
	Departments          []auth.UserDepartmentItem `json:"departments"`
	ManagedDepartmentIDs []string                  `json:"managed_department_ids"`
}

type mockUserResponse struct {
	ID                   string                    `json:"id"`
	DisplayName          *string                   `json:"display_name"`
	Email                *string                   `json:"email"`
	Role                 string                    `json:"role"`
	EmployeeNo           *string                   `json:"employee_no"`
	JobTitle             *string                   `json:"job_title"`
	AvatarURL            *string                   `json:"avatar_url"`
	Departments          []auth.UserDepartmentItem `json:"departments"`
	ManagedDepartmentIDs []string                  `json:"managed_department_ids"`
}

func toUserResponse(u orgentity.User, mem *auth.UserMembership) userResponse {
	depts := []auth.UserDepartmentItem{}
	managed := []string{}
	if mem != nil {
		if mem.Departments != nil {
			depts = mem.Departments
		}
		if mem.ManagedDepartmentIDs != nil {
			managed = mem.ManagedDepartmentIDs
		}
	}
	return userResponse{
		ID:                   u.ID,
		Email:                u.Email,
		DisplayName:          u.DisplayName,
		CreatedAt:            u.CreatedAt,
		Role:                 u.Role,
		AuthProvider:         u.AuthProvider,
		EmployeeNo:           u.EmployeeNo,
		JobTitle:             u.JobTitle,
		AvatarURL:            u.AvatarURL,
		Departments:          depts,
		ManagedDepartmentIDs: managed,
	}
}

func setSessionCookie(c *gin.Context, cfg AuthCookieConfig, token string, maxAgeSeconds int) {
	c.SetSameSite(http.SameSiteLaxMode)
	c.SetCookie(cfg.Name, token, maxAgeSeconds, "/", "", cfg.Secure, true)
}

func clearSessionCookie(c *gin.Context, cfg AuthCookieConfig) {
	c.SetSameSite(http.SameSiteLaxMode)
	c.SetCookie(cfg.Name, "", -1, "/", "", cfg.Secure, true)
}

// RegisterAuthRoutes 注册 /api/v1/auth 全部路由。
func RegisterAuthRoutes(r gin.IRouter, svc *auth.AuthService, cookie AuthCookieConfig) {
	if cookie.Name == "" {
		cookie.Name = filter.DefaultCookieName
	}
	g := r.Group("/api/v1/auth")

	g.GET("/providers", func(c *gin.Context) {
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, gin.H{
			"feishu_enabled":      svc.FeishuEnabled(),
			"local_login_enabled": true,
			"mock_enabled":        svc.MockEnabled(),
		})
	})

	g.POST("/login", func(c *gin.Context) {
		var req loginRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		issued, err := svc.Login(c.Request.Context(), req.Email, req.Password, req.RememberMe, filter.ClientIPKey(c.Request))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		mem, err := svc.GetUserMembership(c.Request.Context(), issued.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		setSessionCookie(c, cookie, issued.Token, issued.MaxAgeSeconds)
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, toUserResponse(issued.User, mem))
	})

	g.GET("/feishu/authorize", func(c *gin.Context) {
		authorizeURL, err := svc.StartFeishuAuthorize(c.Request.Context(), c.Query("return_to"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.Redirect(http.StatusFound, authorizeURL)
	})

	g.GET("/feishu/callback", func(c *gin.Context) {
		if !svc.FeishuEnabled() {
			c.AbortWithStatusJSON(http.StatusConflict, gin.H{"detail": "feishu_not_enabled"})
			return
		}
		code := c.Query("code")
		state := c.Query("state")
		if c.Query("error") != "" || code == "" || state == "" {
			c.AbortWithStatusJSON(http.StatusBadRequest, gin.H{"detail": "invalid_oauth_callback"})
			return
		}
		issued, returnTo, err := svc.CompleteFeishuCallback(c.Request.Context(), code, state)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		setSessionCookie(c, cookie, issued.Token, issued.MaxAgeSeconds)
		c.Header("Cache-Control", "no-store")
		c.Redirect(http.StatusFound, returnTo)
	})

	g.POST("/logout", func(c *gin.Context) {
		if token, err := c.Cookie(cookie.Name); err == nil && token != "" {
			if err := svc.Logout(c.Request.Context(), token); err != nil {
				web.WriteError(c, err)
				return
			}
		}
		clearSessionCookie(c, cookie)
		c.Header("Cache-Control", "no-store")
		c.Status(http.StatusNoContent)
	})

	g.GET("/me", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		mem, err := svc.GetUserMembership(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, toUserResponse(authCtx.User, mem))
	})

	g.PATCH("/me", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req updateCurrentUserRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		updated, err := svc.UpdateDisplayName(c.Request.Context(), *authCtx, req.DisplayName)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		mem, err := svc.GetUserMembership(c.Request.Context(), updated.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, toUserResponse(*updated, mem))
	})

	g.POST("/password", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req changePasswordRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		if err := svc.ChangePassword(c.Request.Context(), *authCtx, req.CurrentPassword, req.NewPassword); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.Status(http.StatusNoContent)
	})

	if svc.MockEnabled() {
		g.GET("/mock/users", func(c *gin.Context) {
			items, err := svc.ListMockUsers(c.Request.Context())
			if err != nil {
				web.WriteError(c, err)
				return
			}
			resp := make([]mockUserResponse, 0, len(items))
			for _, item := range items {
				resp = append(resp, mockUserResponse{
					ID:                   item.User.ID,
					DisplayName:          item.User.DisplayName,
					Email:                item.User.Email,
					Role:                 item.User.Role,
					EmployeeNo:           item.User.EmployeeNo,
					JobTitle:             item.User.JobTitle,
					AvatarURL:            item.User.AvatarURL,
					Departments:          item.Departments,
					ManagedDepartmentIDs: item.ManagedDepartmentIDs,
				})
			}
			c.Header("Cache-Control", "no-store")
			c.JSON(http.StatusOK, gin.H{"items": resp})
		})

		g.POST("/mock/login", func(c *gin.Context) {
			var req mockLoginRequest
			if err := c.ShouldBindJSON(&req); err != nil {
				web.WriteSafeValidationError(c, "request_invalid")
				return
			}
			issued, err := svc.LoginMockUser(c.Request.Context(), req.UserID)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			mem, err := svc.GetUserMembership(c.Request.Context(), issued.User.ID)
			if err != nil {
				web.WriteError(c, err)
				return
			}
			setSessionCookie(c, cookie, issued.Token, issued.MaxAgeSeconds)
			c.Header("Cache-Control", "no-store")
			c.JSON(http.StatusOK, toUserResponse(issued.User, mem))
		})
	}
}
