package controller

import (
	"net/http"

	authmodel "athena-golang/src/auth/model"
	authservice "athena-golang/src/auth/service"
	"athena-golang/src/config"
	orgservice "athena-golang/src/org/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// AuthController 企业身份认证 HTTP 接口（/api/v1/auth）。
type AuthController struct {
	authService *authservice.AuthService
	orgService  *orgservice.OrgService
	props       *config.AthenaProperties
}

func NewAuthController(
	authService *authservice.AuthService,
	orgService *orgservice.OrgService,
	props *config.AthenaProperties,
) *AuthController {
	return &AuthController{
		authService: authService,
		orgService:  orgService,
		props:       props,
	}
}

func (ctl *AuthController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/auth/providers", ctl.Providers)
	r.POST("/api/v1/auth/login", ctl.Login)
	r.GET("/api/v1/auth/feishu/authorize", ctl.FeishuAuthorize)
	r.GET("/api/v1/auth/feishu/callback", ctl.FeishuCallback)
	r.POST("/api/v1/auth/logout", ctl.Logout)
	r.GET("/api/v1/auth/me", ctl.Me)
	r.PATCH("/api/v1/auth/me", ctl.UpdateMe)
	r.POST("/api/v1/auth/password", ctl.ChangePassword)
	r.GET("/api/v1/auth/mock/users", ctl.MockUsers)
	r.POST("/api/v1/auth/mock/login", ctl.MockLogin)
}

func (ctl *AuthController) Providers(c *gin.Context) {
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, ctl.authService.GetProviders())
}

func (ctl *AuthController) Login(c *gin.Context) {
	var body authmodel.LoginRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	clientKey := c.ClientIP()
	if clientKey == "" {
		clientKey = "unknown"
	}
	issued, err := ctl.authService.Login(body.Email, body.Password, body.RememberMe, clientKey)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	membership, err := ctl.orgService.GetUserOrgMembership(issued.User.ID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	ctl.setSessionCookie(c, issued.Token, issued.MaxAgeSeconds)
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, ctl.authService.ToUserResponse(issued.User, membership))
}

func (ctl *AuthController) FeishuAuthorize(c *gin.Context) {
	authorizeURL, err := ctl.authService.BuildFeishuAuthorizeURL(c.Query("return_to"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.Redirect(http.StatusFound, authorizeURL)
}

func (ctl *AuthController) FeishuCallback(c *gin.Context) {
	if c.Query("error") != "" {
		web.WriteError(c, web.ErrBadRequest("invalid_oauth_callback"))
		return
	}
	res, err := ctl.authService.HandleFeishuCallback(c.Query("code"), c.Query("state"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	ctl.setSessionCookie(c, res.Issued.Token, res.Issued.MaxAgeSeconds)
	c.Header("Cache-Control", "no-store")
	c.Redirect(http.StatusFound, res.ReturnTo)
}

func (ctl *AuthController) Logout(c *gin.Context) {
	if token, err := c.Cookie(filter.DefaultCookieName); err == nil && token != "" {
		_ = ctl.authService.Logout(token)
	}
	ctl.clearSessionCookie(c)
	c.Header("Cache-Control", "no-store")
	c.Status(http.StatusNoContent)
}

func (ctl *AuthController) Me(c *gin.Context) {
	authCtx, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	resp, err := ctl.authService.GetMe(authCtx)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, resp)
}

func (ctl *AuthController) UpdateMe(c *gin.Context) {
	authCtx, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body authmodel.UpdateCurrentUserRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	resp, err := ctl.authService.UpdateMe(authCtx, body.DisplayName)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, resp)
}

func (ctl *AuthController) ChangePassword(c *gin.Context) {
	authCtx, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body authmodel.ChangePasswordRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	if err := ctl.authService.ChangePassword(authCtx, body.CurrentPassword, body.NewPassword); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.Status(http.StatusNoContent)
}

func (ctl *AuthController) MockUsers(c *gin.Context) {
	resp, err := ctl.authService.ListMockUsers()
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, resp)
}

func (ctl *AuthController) MockLogin(c *gin.Context) {
	var body authmodel.MockLoginRequest
	if err := c.ShouldBindJSON(&body); err != nil || len(body.UserID) < 1 || len(body.UserID) > 128 {
		web.WriteRequestInvalid(c)
		return
	}
	issued, err := ctl.authService.MockLogin(body.UserID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	membership, err := ctl.orgService.GetUserOrgMembership(issued.User.ID)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	ctl.setSessionCookie(c, issued.Token, issued.MaxAgeSeconds)
	c.Header("Cache-Control", "no-store")
	c.JSON(http.StatusOK, ctl.authService.ToUserResponse(issued.User, membership))
}

func (ctl *AuthController) setSessionCookie(c *gin.Context, token string, maxAgeSeconds int) {
	secure := ctl.props != nil && ctl.props.CookieSecure
	c.SetSameSite(http.SameSiteLaxMode)
	c.SetCookie(filter.DefaultCookieName, token, maxAgeSeconds, "/", "", secure, true)
}

func (ctl *AuthController) clearSessionCookie(c *gin.Context) {
	secure := ctl.props != nil && ctl.props.CookieSecure
	c.SetSameSite(http.SameSiteLaxMode)
	c.SetCookie(filter.DefaultCookieName, "", -1, "/", "", secure, true)
}
