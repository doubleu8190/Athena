package api

import (
	fileentity "athena-golang/src/file/entity"
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"

	"athena-golang/src/file/service"
)

func buildContentDisposition(disposition, filename string) string {
	var b strings.Builder
	for _, r := range filename {
		if r < 128 && ((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || strings.ContainsRune("._- ", r)) {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	fallback := strings.TrimSpace(b.String())
	if fallback == "" {
		if disposition == "inline" {
			fallback = "preview"
		} else {
			fallback = "download"
		}
	}
	encoded := url.PathEscape(filename)
	return fmt.Sprintf(`%s; filename="%s"; filename*=UTF-8''%s`, disposition, fallback, encoded)
}

func streamFileResponse(c *gin.Context, svc *file.SessionFileService, rec *fileentity.SessionFile, disposition string, extraHeaders map[string]string) {
	rc, err := svc.OpenDownload(c.Request.Context(), rec)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	defer rc.Close()

	c.Header("Content-Disposition", buildContentDisposition(disposition, rec.Filename))
	c.Header("Content-Length", strconv.FormatInt(rec.SizeBytes, 10))
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Cache-Control", "private, no-store")
	for k, v := range extraHeaders {
		c.Header(k, v)
	}
	c.Status(http.StatusOK)
	c.Header("Content-Type", rec.MimeType)
	_, _ = io.Copy(c.Writer, rc)
}

// RegisterSessionFileRoutes 注册 /api/v1/sessions/:session_id/files 路由。
func RegisterSessionFileRoutes(r gin.IRouter, svc *file.SessionFileService) {
	g := r.Group("/api/v1/sessions/:session_id/files")

	g.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		idemKey := c.GetHeader("Idempotency-Key")
		if idemKey == "" || len(idemKey) > 128 {
			web.WriteSafeValidationError(c, "idempotency_key_required")
			return
		}
		fh, err := c.FormFile("file")
		if err != nil {
			web.WriteSafeValidationError(c, "file_upload_invalid")
			return
		}
		opened, err := fh.Open()
		if err != nil {
			web.WriteSafeValidationError(c, "file_upload_invalid")
			return
		}
		defer opened.Close()

		res, err := svc.Upload(
			c.Request.Context(),
			c.Param("session_id"),
			authCtx.User.ID,
			idemKey,
			fh.Filename,
			fh.Header.Get("Content-Type"),
			opened,
		)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	g.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		limit, _ := strconv.Atoi(c.DefaultQuery("limit", "50"))
		res, err := svc.List(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Query("after_file_id"), limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	g.GET("/:file_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		rec, err := svc.GetRecord(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("file_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, file.SessionFileDTO{
			ID:               rec.ID,
			SessionID:        rec.SessionID,
			Source:           rec.Source,
			Filename:         rec.Filename,
			Label:            rec.Label,
			MimeType:         rec.MimeType,
			SizeBytes:        rec.SizeBytes,
			SHA256:           rec.SHA256,
			SourceCallID:     rec.SourceCallID,
			OutputIndex:      rec.OutputIndex,
			ExtractionStatus: rec.ExtractionStatus,
			CreatedAt:        rec.CreatedAt,
		})
	})

	g.GET("/:file_id/download", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		rec, err := svc.GetRecord(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("file_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		streamFileResponse(c, svc, rec, "attachment", nil)
	})

	g.GET("/:file_id/preview", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		rec, err := svc.GetRecord(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("file_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		if !file.IsSafeInlinePreviewMIME(rec.MimeType) {
			c.AbortWithStatusJSON(http.StatusUnsupportedMediaType, gin.H{"detail": "file_preview_unsupported"})
			return
		}
		streamFileResponse(c, svc, rec, "inline", map[string]string{
			"Content-Security-Policy": "default-src 'none'; sandbox",
		})
	})

	g.GET("/:file_id/content", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		offset, _ := strconv.Atoi(c.DefaultQuery("offset", "0"))
		if offset < 0 {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		limitBytes, _ := strconv.Atoi(c.DefaultQuery("limit_bytes", "65536"))
		res, err := svc.ReadText(c.Request.Context(), c.Param("session_id"), authCtx.User.ID, c.Param("file_id"), offset, limitBytes)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "private, no-store")
		c.JSON(http.StatusOK, res)
	})
}
