package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"

	"athena-golang/src/access/service"
	"athena-golang/src/knowledge/service"
)

type knowledgeBaseRequest struct {
	Name              string                        `json:"name" binding:"required"`
	Description       *string                       `json:"description"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
}

type knowledgeTextRequest struct {
	Title          string `json:"title"`
	Text           string `json:"text" binding:"required"`
	IdempotencyKey string `json:"idempotency_key"`
}

type knowledgeSearchRequest struct {
	Query string `json:"query" binding:"required"`
	Limit *int   `json:"limit"`
	TopK  *int   `json:"top_k"`
}

// RegisterKnowledgeRoutes 注册 /api/v1/knowledge-bases 与 /api/v1/projects/:project_id/knowledge-bases 路由。
func RegisterKnowledgeRoutes(r gin.IRouter, svc *knowledge.KnowledgeService, projKB *knowledge.ProjectKnowledgeService) {
	kb := r.Group("/api/v1/knowledge-bases")

	kb.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req knowledgeBaseRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		res, err := svc.CreateBase(c.Request.Context(), authCtx.User.ID, req.Name, req.Description, access.VisibilityScope(req.VisibilityScope), req.OwnerDepartmentID, req.VisibilityGrants)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	kb.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListBases(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items})
	})

	kb.GET("/:base_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetBase(c.Request.Context(), authCtx.User.ID, c.Param("base_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	kb.PATCH("/:base_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var patch map[string]any
		if err := c.ShouldBindJSON(&patch); err != nil {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		res, err := svc.PatchBase(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	kb.DELETE("/:base_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		if err := svc.DeleteBase(c.Request.Context(), authCtx.User.ID, c.Param("base_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	kb.POST("/:base_id/documents/text", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req knowledgeTextRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		idem := c.GetHeader("Idempotency-Key")
		if idem == "" {
			idem = req.IdempotencyKey
		}
		res, err := svc.ImportTextDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), "", req.Title, req.Text, idem)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		writeKnowledgeImport(c, res)
	})

	kb.POST("/:base_id/documents/upload", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		fh, err := c.FormFile("file")
		if err != nil {
			web.WriteSafeValidationError(c, "knowledge_file_invalid")
			return
		}
		f, err := fh.Open()
		if err != nil {
			web.WriteSafeValidationError(c, "knowledge_file_invalid")
			return
		}
		defer f.Close()
		res, err := svc.ImportFileDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), "", c.PostForm("title"), fh.Filename, fh.Header.Get("Content-Type"), c.GetHeader("Idempotency-Key"), f)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		writeKnowledgeImport(c, res)
	})

	kb.POST("/:base_id/documents/:document_id/versions/upload", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		fh, err := c.FormFile("file")
		if err != nil {
			web.WriteSafeValidationError(c, "knowledge_file_invalid")
			return
		}
		f, err := fh.Open()
		if err != nil {
			web.WriteSafeValidationError(c, "knowledge_file_invalid")
			return
		}
		defer f.Close()
		res, err := svc.ImportFileDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"), "", fh.Filename, fh.Header.Get("Content-Type"), c.GetHeader("Idempotency-Key"), f)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		writeKnowledgeImport(c, res)
	})

	kb.POST("/:base_id/documents/:document_id/versions/text", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req knowledgeTextRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		idem := c.GetHeader("Idempotency-Key")
		if idem == "" {
			idem = req.IdempotencyKey
		}
		res, err := svc.ImportTextDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"), req.Title, req.Text, idem)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		writeKnowledgeImport(c, res)
	})

	kb.GET("/:base_id/documents", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		page, pageErr := strconv.Atoi(c.DefaultQuery("page", "1"))
		size, sizeErr := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if pageErr != nil || sizeErr != nil || page < 1 || page > 2147483647 || size < 1 || size > 100 {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		items, err := svc.ListDocuments(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), page, size)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items, "page": page, "page_size": size})
	})

	kb.GET("/:base_id/documents/:document_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	kb.GET("/:base_id/documents/:document_id/versions", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListDocumentVersions(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, items)
	})

	kb.PATCH("/:base_id/documents/:document_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var body struct {
			Title string `json:"title" binding:"required"`
		}
		if err := c.ShouldBindJSON(&body); err != nil {
			web.WriteSafeValidationError(c, "document_title_invalid")
			return
		}
		doc, err := svc.RenameDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"), body.Title)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, doc)
	})

	kb.POST("/:base_id/documents/:document_id/versions/:version_id/retry", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		version, err := svc.RetryVersion(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"), c.Param("version_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusAccepted, version)
	})

	kb.GET("/:base_id/documents/:document_id/versions/:version_id/source", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		source, err := svc.OpenSource(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id"), c.Param("version_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		defer source.Reader.Close()
		filename := strings.ReplaceAll(url.QueryEscape(source.Filename), "+", "%20")
		c.DataFromReader(http.StatusOK, source.Size, source.MediaType, source.Reader, map[string]string{
			"Content-Disposition":    "attachment; filename*=UTF-8''" + filename,
			"X-Content-Type-Options": "nosniff",
		})
	})

	kb.DELETE("/:base_id/documents/:document_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		if err := svc.DeleteDocument(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("document_id")); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	kb.POST("/:base_id/search", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req knowledgeSearchRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "knowledge_request_invalid")
			return
		}
		limit := 8
		if req.Limit != nil {
			limit = *req.Limit
		} else if req.TopK != nil {
			limit = *req.TopK
		}
		result, err := svc.Search(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), req.Query, limit)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, result)
	})

	kb.GET("/:base_id/chunks/:chunk_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		chunk, err := svc.GetChunk(c.Request.Context(), authCtx.User.ID, c.Param("base_id"), c.Param("chunk_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, chunk)
	})

	if projKB != nil {
		pk := r.Group("/api/v1/projects/:project_id/knowledge-bases")
		pk.GET("", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			items, err := projKB.List(c.Request.Context(), authCtx.User.ID, c.Param("project_id"))
			if err != nil {
				web.WriteError(c, err)
				return
			}
			c.JSON(http.StatusOK, items)
		})

		pk.PUT("/:base_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			if err := projKB.Bind(c.Request.Context(), authCtx.User.ID, c.Param("project_id"), c.Param("base_id")); err != nil {
				web.WriteError(c, err)
				return
			}
			c.Status(http.StatusNoContent)
		})

		pk.DELETE("/:base_id", func(c *gin.Context) {
			authCtx, ok := filter.GetCurrentAuth(c)
			if !ok {
				c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
				return
			}
			if err := projKB.Unbind(c.Request.Context(), authCtx.User.ID, c.Param("project_id"), c.Param("base_id")); err != nil {
				web.WriteError(c, err)
				return
			}
			c.Status(http.StatusNoContent)
		})
	}
}

func writeKnowledgeImport(c *gin.Context, res *knowledge.KnowledgeImportDTO) {
	c.JSON(http.StatusAccepted, gin.H{
		"document_id": res.Document.ID, "version_id": res.Version.ID, "state": res.Version.State,
		"status_url": "/api/v1/knowledge-bases/" + res.Document.KnowledgeBaseID + "/documents/" + res.Document.ID,
	})
}
