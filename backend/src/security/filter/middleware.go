package filter

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
)

const (
	DefaultCookieName      = "athena_session"
	NotAuthenticatedCode   = "not_authenticated"
	OriginNotAllowedCode   = "origin_not_allowed"
	contextAuthKey         = "_pre_auth_context"
	maxPersonalMarkdownLen = 256*1024 + 64*1024
)

// AuthAuthenticator 抽象会话认证能力，便于中间件单测。
type AuthAuthenticator interface {
	Authenticate(ctx context.Context, token string) (*auth.AuthContext, error)
}

// NormalizeOrigin 把 http(s) origin 规范化为小写 scheme、host 与可选非默认端口。
func NormalizeOrigin(value string) string {
	trimmed := strings.TrimSpace(value)
	if trimmed == "" {
		return ""
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return ""
	}
	scheme := strings.ToLower(u.Scheme)
	if (scheme != "http" && scheme != "https") || u.Hostname() == "" {
		return ""
	}
	if (u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.Fragment != "" || u.User != nil {
		return ""
	}
	host := strings.ToLower(u.Hostname())
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	port := u.Port()
	defaultPort := "80"
	if scheme == "https" {
		defaultPort = "443"
	}
	netloc := host
	if port != "" && port != defaultPort {
		netloc = host + ":" + port
	}
	return scheme + "://" + netloc
}

// IsOriginAllowed 判断写请求 Origin 是否与请求源或公开源同源。
func IsOriginAllowed(method, suppliedOrigin, requestOrigin, configuredPublicOrigin string) bool {
	m := strings.ToUpper(method)
	if m == http.MethodGet || m == http.MethodHead || m == http.MethodOptions {
		return true
	}
	if suppliedOrigin == "" {
		return true
	}
	submitted := NormalizeOrigin(suppliedOrigin)
	if submitted == "" {
		return false
	}
	if reqNorm := NormalizeOrigin(requestOrigin); reqNorm != "" && submitted == reqNorm {
		return true
	}
	if pubNorm := NormalizeOrigin(configuredPublicOrigin); pubNorm != "" && submitted == pubNorm {
		return true
	}
	return false
}

func resolveRequestOrigin(r *http.Request) string {
	scheme := "http"
	if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "https"
	}
	if r.Host != "" {
		if norm := NormalizeOrigin(scheme + "://" + r.Host); norm != "" {
			return norm
		}
	}
	return ""
}

func isPublicAuthRoute(method, path string) bool {
	m := strings.ToUpper(method)
	switch {
	case m == http.MethodGet && path == "/api/v1/auth/providers":
		return true
	case m == http.MethodPost && path == "/api/v1/auth/login":
		return true
	case m == http.MethodPost && path == "/api/v1/auth/logout":
		return true
	case m == http.MethodGet && path == "/api/v1/auth/feishu/authorize":
		return true
	case m == http.MethodGet && path == "/api/v1/auth/feishu/callback":
		return true
	case m == http.MethodGet && path == "/api/v1/auth/mock/users":
		return true
	case m == http.MethodPost && path == "/api/v1/auth/mock/login":
		return true
	default:
		return false
	}
}

func isPathUnderPrefix(path, prefix string) bool {
	return path == prefix || strings.HasPrefix(path, prefix+"/")
}

// AuthPrecheckMiddleware 全局前置同源校验与登录态鉴权中间件。
func AuthPrecheckMiddleware(authenticator AuthAuthenticator, cookieName, publicOrigin string) gin.HandlerFunc {
	if cookieName == "" {
		cookieName = DefaultCookieName
	}
	return func(c *gin.Context) {
		path := c.Request.URL.Path
		if !isPathUnderPrefix(path, "/api/v1") {
			c.Next()
			return
		}

		if origin := c.GetHeader("Origin"); origin != "" {
			if !IsOriginAllowed(c.Request.Method, origin, resolveRequestOrigin(c.Request), publicOrigin) {
				c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": OriginNotAllowedCode})
				return
			}
		}

		if isPublicAuthRoute(c.Request.Method, path) {
			c.Next()
			return
		}

		token, err := c.Cookie(cookieName)
		if err != nil || token == "" || authenticator == nil {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": NotAuthenticatedCode})
			return
		}
		authCtx, err := authenticator.Authenticate(c.Request.Context(), token)
		if err != nil {
			c.AbortWithStatusJSON(http.StatusServiceUnavailable, gin.H{"detail": "database_unavailable"})
			return
		}
		if authCtx == nil {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": NotAuthenticatedCode})
			return
		}

		if isPathUnderPrefix(path, "/api/v1/admin") {
			if isPathUnderPrefix(path, "/api/v1/admin/skills") || isPathUnderPrefix(path, "/api/v1/admin/skill-executions") {
				if authCtx.User.Role != "super_admin" && authCtx.User.Role != "dept_admin" {
					c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": "admin_required"})
					return
				}
			} else if authCtx.User.Role != "super_admin" {
				c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"detail": "admin_required"})
				return
			}
		}

		c.Set(contextAuthKey, authCtx)
		c.Next()
	}
}

// GetCurrentAuth 从上下文获取前置鉴权缓存的 AuthContext。
func GetCurrentAuth(c *gin.Context) (*auth.AuthContext, bool) {
	v, ok := c.Get(contextAuthKey)
	if !ok {
		return nil, false
	}
	ctx, ok := v.(*auth.AuthContext)
	return ctx, ok && ctx != nil
}

// UploadPolicy 单类上传入口的请求体大小与并发槽位准入策略。
type UploadPolicy struct {
	MaximumBytes      int64
	OverflowCode      string
	CapacityErrorCode string
	sem               chan struct{}
}

// UploadAdmissionMiddleware 复刻 Athena_v2 五类上传入口的请求体大小与并发限流保护。
func UploadAdmissionMiddleware() gin.HandlerFunc {
	policies := map[string]*UploadPolicy{
		"knowledge": {
			MaximumBytes:      22 * 1024 * 1024,
			OverflowCode:      "document_file_too_large",
			CapacityErrorCode: "knowledge_upload_capacity_exceeded",
			sem:               make(chan struct{}, 4),
		},
		"skill": {
			MaximumBytes:      26 * 1024 * 1024,
			OverflowCode:      "skill_zip_too_large",
			CapacityErrorCode: "skill_upload_capacity_exceeded",
			sem:               make(chan struct{}, 2),
		},
		"session_file": {
			MaximumBytes:      52 * 1024 * 1024,
			OverflowCode:      "document_file_too_large",
			CapacityErrorCode: "session_file_upload_capacity_exceeded",
			sem:               make(chan struct{}, 4),
		},
		"personal_markdown": {
			MaximumBytes:      maxPersonalMarkdownLen,
			OverflowCode:      "skill_markdown_too_large",
			CapacityErrorCode: "upload_capacity_exceeded",
			sem:               make(chan struct{}, 4),
		},
		"personal_json": {
			MaximumBytes:      2 * 1024 * 1024,
			OverflowCode:      "skill_personal_request_too_large",
			CapacityErrorCode: "upload_capacity_exceeded",
			sem:               make(chan struct{}, 8),
		},
	}

	return func(c *gin.Context) {
		kind := matchUploadKind(c.Request.Method, c.Request.URL.Path)
		if kind == "" {
			c.Next()
			return
		}
		p := policies[kind]
		if cl := c.GetHeader("Content-Length"); cl != "" {
			if parsed, err := strconv.ParseInt(strings.TrimSpace(cl), 10, 64); err == nil && parsed > p.MaximumBytes {
				c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"detail": p.OverflowCode})
				return
			}
		}

		select {
		case p.sem <- struct{}{}:
			defer func() { <-p.sem }()
		default:
			c.AbortWithStatusJSON(http.StatusTooManyRequests, gin.H{"detail": p.CapacityErrorCode})
			return
		}

		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, p.MaximumBytes)
		c.Next()

		var maxBytesErr *http.MaxBytesError
		if len(c.Errors) > 0 && errors.As(c.Errors.Last().Err, &maxBytesErr) {
			if !c.Writer.Written() {
				c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"detail": p.OverflowCode})
			}
		}
	}
}

func matchUploadKind(method, path string) string {
	if strings.ToUpper(method) != http.MethodPost {
		return ""
	}
	if strings.HasPrefix(path, "/api/v1/knowledge-bases/") &&
		(strings.HasSuffix(path, "/documents/upload") || strings.HasSuffix(path, "/versions/upload")) {
		return "knowledge"
	}
	if path == "/api/v1/admin/skills/import" ||
		(strings.HasPrefix(path, "/api/v1/admin/skills/") && strings.HasSuffix(path, "/versions")) {
		return "skill"
	}
	if strings.HasPrefix(path, "/api/v1/sessions/") && strings.HasSuffix(path, "/files") {
		return "session_file"
	}
	if path == "/api/v1/me/skills/parse" || path == "/api/v1/admin/skills/parse-markdown" {
		return "personal_markdown"
	}
	if path == "/api/v1/me/skills" || path == "/api/v1/admin/skills/markdown" ||
		(strings.HasPrefix(path, "/api/v1/me/skills/") && strings.HasSuffix(path, "/versions")) ||
		(strings.HasPrefix(path, "/api/v1/admin/skills/") && strings.HasSuffix(path, "/versions/markdown")) {
		return "personal_json"
	}
	return ""
}

func ClientIPKey(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil || host == "" {
		if r.RemoteAddr != "" {
			return r.RemoteAddr
		}
		return "unknown"
	}
	return host
}
