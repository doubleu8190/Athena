package filter

import (
	"log"
	"net/http"
	"strings"

	"athena-golang/src/config"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

const (
	DefaultCookieName  = "athena_session"
	PreAuthContextAttr = "_pre_auth_context"
	NotAuthenticated   = "not_authenticated"
	OriginNotAllowed   = "origin_not_allowed"
	AdminRequired      = "admin_required"
)

const (
	apiPrefix          = "/api/v1"
	adminPrefix        = "/api/v1/admin"
	skillManagerPrefix = "/api/v1/admin/skills"
)

var publicAuthRoutes = map[string]bool{
	"GET /api/v1/auth/providers":        true,
	"POST /api/v1/auth/login":           true,
	"POST /api/v1/auth/logout":          true,
	"GET /api/v1/auth/feishu/authorize": true,
	"GET /api/v1/auth/feishu/callback":  true,
	"GET /api/v1/auth/mock/users":       true,
	"POST /api/v1/auth/mock/login":      true,
}

// AuthPrecheckMiddleware 对应 AuthPrecheckFilter，在路由分发前执行同源校验、Cookie 鉴权与管理端角色预检。
func AuthPrecheckMiddleware(authenticator secmodel.Authenticator, props *config.AthenaProperties) gin.HandlerFunc {
	publicOrigin := ""
	if props != nil {
		publicOrigin = props.PublicOrigin
	}
	return func(c *gin.Context) {
		path := c.Request.URL.Path
		method := strings.ToUpper(c.Request.Method)

		if !isPathUnderPrefix(path, apiPrefix) || method == "OPTIONS" {
			c.Next()
			return
		}

		if !safeMethods[method] {
			origins := c.Request.Header.Values("Origin")
			if len(origins) > 0 {
				reqOrigin := resolveRequestOrigin(c.Request)
				for _, supplied := range origins {
					if !IsOriginAllowed(method, supplied, reqOrigin, publicOrigin) {
						c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": OriginNotAllowed})
						return
					}
				}
			}
		}

		if publicAuthRoutes[method+" "+path] {
			c.Next()
			return
		}

		if authenticator == nil {
			c.Next()
			return
		}

		token, err := c.Cookie(DefaultCookieName)
		if err != nil || token == "" {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": NotAuthenticated})
			return
		}

		authCtx, err := authenticator.Authenticate(token)
		if err != nil {
			log.Printf("auth_precheck_error path=%s err=%v", path, err)
			c.AbortWithStatusJSON(http.StatusServiceUnavailable, gin.H{"detail": "database_unavailable"})
			return
		}
		if authCtx == nil {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": NotAuthenticated})
			return
		}

		isAdminPath := isPathUnderPrefix(path, adminPrefix)
		isSkillManagerPath := isPathUnderPrefix(path, skillManagerPrefix)
		if isSkillManagerPath {
			if authCtx.User.Role != secmodel.UserRoleSuperAdmin && authCtx.User.Role != secmodel.UserRoleDeptAdmin {
				c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": AdminRequired})
				return
			}
		} else if isAdminPath && authCtx.User.Role != secmodel.UserRoleSuperAdmin {
			c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": AdminRequired})
			return
		}

		c.Set(PreAuthContextAttr, authCtx)
		c.Next()
	}
}

func CurrentAuth(c *gin.Context) *secmodel.AuthContext {
	v, ok := c.Get(PreAuthContextAttr)
	if !ok {
		return nil
	}
	ctx, _ := v.(*secmodel.AuthContext)
	return ctx
}

func RequireAuth(c *gin.Context) (*secmodel.AuthContext, error) {
	ctx := CurrentAuth(c)
	if ctx == nil {
		return nil, web.ErrUnauthorized(NotAuthenticated)
	}
	return ctx, nil
}

func isPathUnderPrefix(path, prefix string) bool {
	return path == prefix || strings.HasPrefix(path, prefix+"/")
}

func resolveRequestOrigin(req *http.Request) string {
	scheme := "http"
	if req.TLS != nil || strings.EqualFold(req.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "https"
	}
	if req.Host != "" {
		if norm := NormalizeOrigin(scheme + "://" + strings.TrimSpace(req.Host)); norm != "" {
			return norm
		}
	}
	return ""
}
