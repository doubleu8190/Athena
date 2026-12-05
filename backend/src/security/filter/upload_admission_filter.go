package filter

import (
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"

	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

const (
	maxPersonalMarkdownBytes          = 1024 * 1024
	personalMarkdownMultipartOverhead = 64 * 1024
	personalJSONMaximum               = 2 * 1024 * 1024
)

// UploadPolicy 上传准入策略。
type UploadPolicy struct {
	Kind         string
	MaximumBytes int64
	OverflowCode string
}

var uploadPolicies = map[string]UploadPolicy{
	"knowledge": {
		Kind:         "knowledge",
		MaximumBytes: 22 * 1024 * 1024,
		OverflowCode: "document_file_too_large",
	},
	"skill": {
		Kind:         "skill",
		MaximumBytes: 26 * 1024 * 1024,
		OverflowCode: "skill_zip_too_large",
	},
	"session_file": {
		Kind:         "session_file",
		MaximumBytes: 52 * 1024 * 1024,
		OverflowCode: "document_file_too_large",
	},
	"personal_markdown": {
		Kind:         "personal_markdown",
		MaximumBytes: maxPersonalMarkdownBytes + personalMarkdownMultipartOverhead,
		OverflowCode: "skill_markdown_too_large",
	},
	"personal_json": {
		Kind:         "personal_json",
		MaximumBytes: personalJSONMaximum,
		OverflowCode: "skill_personal_request_too_large",
	},
}

// PayloadTooLargeError 流式读取超过上传限制时返回的错误。
type PayloadTooLargeError struct {
	OverflowCode string
}

func (e *PayloadTooLargeError) Error() string {
	return e.OverflowCode
}

// MatchUploadPolicy 根据 HTTP 方法与请求路径匹配上传准入策略；非上传写入口返回 nil。
func MatchUploadPolicy(method, path string) *UploadPolicy {
	if !strings.EqualFold(method, http.MethodPost) || path == "" {
		return nil
	}
	if strings.HasPrefix(path, "/api/v1/knowledge-bases/") &&
		(strings.HasSuffix(path, "/documents/upload") || strings.HasSuffix(path, "/versions/upload")) {
		p := uploadPolicies["knowledge"]
		return &p
	}
	if path == "/api/v1/admin/skills/import" ||
		(strings.HasPrefix(path, "/api/v1/admin/skills/") && strings.HasSuffix(path, "/versions")) {
		p := uploadPolicies["skill"]
		return &p
	}
	if strings.HasPrefix(path, "/api/v1/sessions/") && strings.HasSuffix(path, "/files") {
		p := uploadPolicies["session_file"]
		return &p
	}
	if path == "/api/v1/me/skills/parse" || path == "/api/v1/admin/skills/parse-markdown" {
		p := uploadPolicies["personal_markdown"]
		return &p
	}
	if path == "/api/v1/me/skills" ||
		path == "/api/v1/admin/skills/markdown" ||
		(strings.HasPrefix(path, "/api/v1/me/skills/") && strings.HasSuffix(path, "/versions")) ||
		(strings.HasPrefix(path, "/api/v1/admin/skills/") && strings.HasSuffix(path, "/versions/markdown")) {
		p := uploadPolicies["personal_json"]
		return &p
	}
	return nil
}

// UploadAdmissionMiddleware 对应 UploadAdmissionFilter，基于 Content-Length 预检与流式字节计数拦截超大请求体。
func UploadAdmissionMiddleware() gin.HandlerFunc {
	return func(c *gin.Context) {
		policy := MatchUploadPolicy(c.Request.Method, c.Request.URL.Path)
		if policy == nil {
			c.Next()
			return
		}
		if cl, ok := parseContentLength(c.Request); ok && cl > policy.MaximumBytes {
			c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"detail": policy.OverflowCode})
			return
		}
		c.Request.Body = &limitedReadCloser{
			rc:           c.Request.Body,
			maximumBytes: policy.MaximumBytes,
			overflowCode: policy.OverflowCode,
		}
		c.Next()
		for _, ge := range c.Errors {
			var ptl *PayloadTooLargeError
			if errors.As(ge.Err, &ptl) && !c.Writer.Written() {
				c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"detail": ptl.OverflowCode})
				return
			}
		}
	}
}

// WriteUploadRequestError preserves the admission error returned by the body reader.
func WriteUploadRequestError(c *gin.Context, err error) {
	var overflow *PayloadTooLargeError
	if errors.As(err, &overflow) {
		c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"detail": overflow.OverflowCode})
		return
	}
	web.WriteRequestInvalid(c)
}

func parseContentLength(req *http.Request) (int64, bool) {
	var largest int64 = -1
	for _, raw := range req.Header.Values("Content-Length") {
		if parsed, err := strconv.ParseInt(strings.TrimSpace(raw), 10, 64); err == nil && parsed >= 0 {
			if parsed > largest {
				largest = parsed
			}
		}
	}
	if largest < 0 && req.ContentLength >= 0 {
		largest = req.ContentLength
	}
	return largest, largest >= 0
}

type limitedReadCloser struct {
	rc           io.ReadCloser
	maximumBytes int64
	overflowCode string
	read         int64
}

func (l *limitedReadCloser) Read(p []byte) (int, error) {
	n, err := l.rc.Read(p)
	if n > 0 {
		l.read += int64(n)
		if l.read > l.maximumBytes {
			return n, &PayloadTooLargeError{OverflowCode: l.overflowCode}
		}
	}
	return n, err
}

func (l *limitedReadCloser) Close() error {
	return l.rc.Close()
}
