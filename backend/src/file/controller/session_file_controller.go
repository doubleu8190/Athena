package controller

import (
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	filemodel "athena-golang/src/file/model"
	fileservice "athena-golang/src/file/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type SessionFileController struct {
	service *fileservice.SessionFileService
}

func NewSessionFileController(service *fileservice.SessionFileService) *SessionFileController {
	return &SessionFileController{service: service}
}

func (ctl *SessionFileController) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/sessions/:session_id/files", ctl.UploadFile)
	r.GET("/api/v1/sessions/:session_id/files", ctl.ListFiles)
	r.GET("/api/v1/sessions/:session_id/files/:file_id", ctl.GetFile)
	r.GET("/api/v1/sessions/:session_id/files/:file_id/download", ctl.DownloadFile)
	r.GET("/api/v1/sessions/:session_id/files/:file_id/preview", ctl.PreviewFile)
	r.GET("/api/v1/sessions/:session_id/files/:file_id/content", ctl.GetFileContent)
}

func (ctl *SessionFileController) UploadFile(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	idempKey := c.GetHeader("Idempotency-Key")
	fh, err := c.FormFile("file")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	uploaded, err := ctl.service.Upload(c.Request.Context(), c.Param("session_id"), auth.User.ID, idempKey, fh)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, uploaded)
}

func (ctl *SessionFileController) ListFiles(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	limit, err := strconv.Atoi(c.DefaultQuery("limit", "50"))
	if err != nil || limit < 1 || limit > 100 {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.List(c.Param("session_id"), auth.User.ID, c.Query("after_file_id"), limit)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SessionFileController) GetFile(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.service.Get(c.Param("session_id"), auth.User.ID, c.Param("file_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SessionFileController) DownloadFile(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	dl, err := ctl.service.OpenDownload(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("file_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	streamFileResponse(c, dl, "attachment", "")
}

func (ctl *SessionFileController) PreviewFile(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	dl, err := ctl.service.OpenPreview(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("file_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	streamFileResponse(c, dl, "inline", "default-src 'none'; sandbox")
}

func (ctl *SessionFileController) GetFileContent(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	offset, err := strconv.ParseInt(c.DefaultQuery("offset", "0"), 10, 64)
	if err != nil || offset < 0 {
		web.WriteRequestInvalid(c)
		return
	}
	limitBytes, err := strconv.Atoi(c.DefaultQuery("limit_bytes", "65536"))
	if err != nil || limitBytes < 1 || limitBytes > 65536 {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.service.ReadText(c.Request.Context(), c.Param("session_id"), auth.User.ID, c.Param("file_id"), offset, limitBytes)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.Header("Cache-Control", "private, no-store")
	c.JSON(http.StatusOK, res)
}

func streamFileResponse(c *gin.Context, dl *filemodel.DownloadedFileStream, disposition, csp string) {
	defer dl.Stream.Close()
	defaultName := "download"
	if disposition == "inline" {
		defaultName = "preview"
	}
	fallback := buildASCIIFallback(dl.File.Filename, defaultName)
	encoded := strings.ReplaceAll(url.QueryEscape(dl.File.Filename), "+", "%20")
	c.Header("Content-Disposition", fmt.Sprintf(`%s; filename="%s"; filename*=UTF-8''%s`, disposition, fallback, encoded))
	c.Header("Content-Length", strconv.FormatInt(dl.File.SizeBytes, 10))
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Cache-Control", "private, no-store")
	if csp != "" {
		c.Header("Content-Security-Policy", csp)
	}
	c.Header("Content-Type", dl.File.MimeType)
	c.Status(http.StatusOK)
	_, _ = io.Copy(c.Writer, dl.Stream)
}

func buildASCIIFallback(filename, defaultName string) string {
	var sb strings.Builder
	for i := 0; i < len(filename); i++ {
		ch := filename[i]
		if ch < 128 && ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-' || ch == ' ') {
			sb.WriteByte(ch)
		} else {
			sb.WriteByte('_')
		}
	}
	res := strings.TrimSpace(sb.String())
	if res == "" {
		return defaultName
	}
	return res
}
