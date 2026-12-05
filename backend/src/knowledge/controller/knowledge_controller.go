package controller

import (
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	kbmodel "athena-golang/src/knowledge/model"
	kbservice "athena-golang/src/knowledge/service"
	"athena-golang/src/security/filter"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

// KnowledgeController 对应 KnowledgeController.java（/api/v1/knowledge-bases）。
type KnowledgeController struct {
	kbService     *kbservice.KnowledgeService
	docService    *kbservice.KnowledgeDocumentService
	searchService *kbservice.KnowledgeSearchService
}

func NewKnowledgeController(
	kbService *kbservice.KnowledgeService,
	docService *kbservice.KnowledgeDocumentService,
	searchService *kbservice.KnowledgeSearchService,
) *KnowledgeController {
	return &KnowledgeController{
		kbService:     kbService,
		docService:    docService,
		searchService: searchService,
	}
}

func (ctl *KnowledgeController) RegisterRoutes(r gin.IRoutes) {
	r.POST("/api/v1/knowledge-bases", ctl.CreateBase)
	r.GET("/api/v1/knowledge-bases", ctl.ListBases)
	r.GET("/api/v1/knowledge-bases/:base_id", ctl.GetBase)
	r.PATCH("/api/v1/knowledge-bases/:base_id", ctl.PatchBase)
	r.DELETE("/api/v1/knowledge-bases/:base_id", ctl.DeleteBase)

	r.POST("/api/v1/knowledge-bases/:base_id/documents/text", ctl.CreateTextDocument)
	r.POST("/api/v1/knowledge-bases/:base_id/documents/upload", ctl.UploadDocument)
	r.POST("/api/v1/knowledge-bases/:base_id/documents/:document_id/versions/upload", ctl.ReplaceUploadDocument)
	r.POST("/api/v1/knowledge-bases/:base_id/documents/:document_id/versions/text", ctl.ReplaceTextDocument)
	r.GET("/api/v1/knowledge-bases/:base_id/documents", ctl.ListDocuments)
	r.GET("/api/v1/knowledge-bases/:base_id/documents/:document_id", ctl.GetDocument)
	r.GET("/api/v1/knowledge-bases/:base_id/documents/:document_id/versions", ctl.ListVersions)
	r.POST("/api/v1/knowledge-bases/:base_id/documents/:document_id/versions/:version_id/retry", ctl.RetryVersion)
	r.PATCH("/api/v1/knowledge-bases/:base_id/documents/:document_id", ctl.PatchDocument)
	r.DELETE("/api/v1/knowledge-bases/:base_id/documents/:document_id", ctl.DeleteDocument)
	r.GET("/api/v1/knowledge-bases/:base_id/documents/:document_id/download", ctl.DownloadDocument)
	r.GET("/api/v1/knowledge-bases/:base_id/documents/:document_id/versions/:version_id/source", ctl.DownloadVersionSource)
	r.GET("/api/v1/knowledge-bases/:base_id/chunks/:chunk_id", ctl.GetChunk)
	r.POST("/api/v1/knowledge-bases/search", ctl.Search)
	r.POST("/api/v1/knowledge-bases/:base_id/search", ctl.SearchInBase)
}

func (ctl *KnowledgeController) CreateBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeBaseRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.kbService.CreateBase(auth.User.ID, &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *KnowledgeController) ListBases(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
	pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
	res, err := ctl.kbService.ListBases(auth.User.ID, max(1, page), min(100, max(1, pageSize)), c.Query("visibility_scope"), c.Query("owner_department_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) GetBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.kbService.GetBase(auth.User.ID, c.Param("base_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) PatchBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeBasePatchRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.kbService.UpdateBase(auth.User.ID, c.Param("base_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) DeleteBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.kbService.DeleteBase(auth.User.ID, c.Param("base_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *KnowledgeController) CreateTextDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeTextRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.docService.ImportText(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.GetHeader("Idempotency-Key"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *KnowledgeController) UploadDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	fh, err := c.FormFile("file")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	f, err := fh.Open()
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	data, err := io.ReadAll(io.LimitReader(f, 22*1024*1024))
	_ = f.Close()
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.docService.ImportUpload(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.GetHeader("Idempotency-Key"), fh.Filename, fh.Header.Get("Content-Type"), data)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *KnowledgeController) ListDocuments(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
	pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
	res, err := ctl.docService.ListDocuments(auth.User.ID, c.Param("base_id"), max(1, page), min(100, max(1, pageSize)))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) GetDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.docService.GetDocument(auth.User.ID, c.Param("base_id"), c.Param("document_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) DeleteDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.docService.DeleteDocument(auth.User.ID, c.Param("base_id"), c.Param("document_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *KnowledgeController) DownloadDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	filename, mimeType, rc, err := ctl.docService.OpenSourceDownload(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.Param("document_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	defer rc.Close()
	encoded := strings.ReplaceAll(url.QueryEscape(filename), "+", "%20")
	c.Header("Content-Disposition", fmt.Sprintf(`attachment; filename*=UTF-8''%s`, encoded))
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Cache-Control", "private, no-store")
	c.Header("Content-Type", mimeType)
	c.Status(http.StatusOK)
	_, _ = io.Copy(c.Writer, rc)
}

func (ctl *KnowledgeController) ReplaceUploadDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	fh, err := c.FormFile("file")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	f, err := fh.Open()
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	data, err := io.ReadAll(io.LimitReader(f, 22*1024*1024))
	_ = f.Close()
	if err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.docService.ReplaceUpload(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.Param("document_id"), c.GetHeader("Idempotency-Key"), fh.Filename, fh.Header.Get("Content-Type"), data)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusAccepted, res)
}

func (ctl *KnowledgeController) ReplaceTextDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeTextRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.docService.ReplaceText(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.Param("document_id"), c.GetHeader("Idempotency-Key"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusAccepted, res)
}

func (ctl *KnowledgeController) ListVersions(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.docService.ListVersions(auth.User.ID, c.Param("base_id"), c.Param("document_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) RetryVersion(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.docService.RetryVersion(auth.User.ID, c.Param("base_id"), c.Param("document_id"), c.Param("version_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusAccepted, res)
}

func (ctl *KnowledgeController) PatchDocument(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeDocumentPatchRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	res, err := ctl.docService.RenameDocument(auth.User.ID, c.Param("base_id"), c.Param("document_id"), body.Title)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) DownloadVersionSource(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	filename, mimeType, rc, err := ctl.docService.OpenVersionSourceDownload(c.Request.Context(), auth.User.ID, c.Param("base_id"), c.Param("document_id"), c.Param("version_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	defer rc.Close()
	encoded := strings.ReplaceAll(url.QueryEscape(filename), "+", "%20")
	c.Header("Content-Disposition", fmt.Sprintf(`attachment; filename*=UTF-8''%s`, encoded))
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Cache-Control", "private, no-store")
	c.Header("Content-Type", mimeType)
	c.Status(http.StatusOK)
	_, _ = io.Copy(c.Writer, rc)
}

func (ctl *KnowledgeController) GetChunk(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.searchService.GetChunk(auth.User.ID, c.Param("base_id"), c.Param("chunk_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) Search(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeSearchRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	topK := 8
	if body.Limit != nil {
		topK = *body.Limit
	} else if body.TopK != nil {
		topK = *body.TopK
	}
	res, err := ctl.searchService.Search(c.Request.Context(), auth.User.ID, body.Query, body.KnowledgeBaseIDs, topK)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *KnowledgeController) SearchInBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body kbmodel.KnowledgeSearchRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		web.WriteRequestInvalid(c)
		return
	}
	topK := 8
	if body.Limit != nil {
		topK = *body.Limit
	} else if body.TopK != nil {
		topK = *body.TopK
	}
	res, err := ctl.searchService.Search(c.Request.Context(), auth.User.ID, body.Query, []string{c.Param("base_id")}, topK)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

// ProjectKnowledgeController 对应 ProjectKnowledgeController.java（/api/v1/projects/{project_id}/knowledge-bases）。
type ProjectKnowledgeController struct {
	kbService *kbservice.KnowledgeService
}

func NewProjectKnowledgeController(kbService *kbservice.KnowledgeService) *ProjectKnowledgeController {
	return &ProjectKnowledgeController{kbService: kbService}
}

func (ctl *ProjectKnowledgeController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/projects/:project_id/knowledge-bases", ctl.ListProjectKnowledgeBases)
	r.PUT("/api/v1/projects/:project_id/knowledge-bases/:base_id", ctl.BindKnowledgeBase)
	r.DELETE("/api/v1/projects/:project_id/knowledge-bases/:base_id", ctl.UnbindKnowledgeBase)
}

func (ctl *ProjectKnowledgeController) ListProjectKnowledgeBases(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.kbService.ListProjectBases(auth.User.ID, c.Param("project_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *ProjectKnowledgeController) BindKnowledgeBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.kbService.BindProjectBase(auth.User.ID, c.Param("project_id"), c.Param("base_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *ProjectKnowledgeController) UnbindKnowledgeBase(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	if err := ctl.kbService.UnbindProjectBase(auth.User.ID, c.Param("project_id"), c.Param("base_id")); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}
