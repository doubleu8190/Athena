package api

import (
	"athena-golang/src/security/filter"
	web "athena-golang/src/web"
	"encoding/json"
	"io"
	"net/http"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"
	"gopkg.in/yaml.v3"

	"athena-golang/src/access/service"
	"athena-golang/src/skill/runtime"
	"athena-golang/src/skill/service"
)

type markdownSkillRequest struct {
	Slug              string                        `json:"slug"`
	Name              string                        `json:"name"`
	Description       string                        `json:"description"`
	Guide             string                        `json:"guide"`
	Markdown          string                        `json:"markdown"`
	Scope             string                        `json:"scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
	IdempotencyKey    string                        `json:"idempotency_key"`
	Enabled           *bool                         `json:"enabled"`
	Featured          *bool                         `json:"featured"`
	StarterPrompt     *string                       `json:"starter_prompt"`
}

func resolveSkillMarkdown(req markdownSkillRequest) (string, bool) {
	if strings.TrimSpace(req.Markdown) != "" {
		return req.Markdown, true
	}
	name := strings.TrimSpace(req.Name)
	desc := strings.TrimSpace(req.Description)
	guide := strings.TrimSpace(req.Guide)
	if name == "" || guide == "" {
		return "", false
	}
	fm := map[string]any{
		"name":        name,
		"description": desc,
	}
	if strings.TrimSpace(req.Slug) != "" {
		fm["slug"] = strings.TrimSpace(req.Slug)
	}
	if req.StarterPrompt != nil && strings.TrimSpace(*req.StarterPrompt) != "" {
		fm["starter_prompt"] = strings.TrimSpace(*req.StarterPrompt)
	}
	fmBytes, _ := yaml.Marshal(fm)
	return "---\n" + string(fmBytes) + "---\n\n" + guide + "\n", true
}

// RegisterSkillRoutes 注册 /api/v1/skills、/api/v1/me/skills 与 /api/v1/admin/skills 路由。
func RegisterSkillRoutes(r gin.IRouter, svc *skill.SkillService) {
	// 普通用户可用技能目录
	r.GET("/api/v1/skills", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListUserDirectory(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items})
	})

	// 个人 Markdown Skills
	me := r.Group("/api/v1/me/skills")
	me.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListPersonal(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items})
	})

	me.POST("/parse", func(c *gin.Context) {
		var req struct {
			Markdown string `json:"markdown" binding:"required"`
		}
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		parsed, err := skillrt.ParseMarkdownSkill(req.Markdown)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, parsed)
	})

	me.POST("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req markdownSkillRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		md, ok := resolveSkillMarkdown(req)
		if !ok {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		enabled := true
		if req.Enabled != nil {
			enabled = *req.Enabled
		}
		res, err := svc.CreateMarkdownSkill(c.Request.Context(), authCtx.User.ID, access.VisibilityPersonal, nil, nil, req.Slug, md, req.IdempotencyKey, enabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	me.GET("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetByID(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), true)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	me.PATCH("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var patch map[string]any
		if err := c.ShouldBindJSON(&patch); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.UpdateMeta(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), true, patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	me.DELETE("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		if err := svc.Delete(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), true); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	// 企业/部门级 Skills 管理（super_admin 与 dept_admin 可访问）
	ad := r.Group("/api/v1/admin/skills")
	ad.GET("", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListAdmin(c.Request.Context(), authCtx.User.ID)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items})
	})

	ad.POST("/parse-markdown", func(c *gin.Context) {
		var req struct {
			Markdown string `json:"markdown" binding:"required"`
		}
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		parsed, err := skillrt.ParseMarkdownSkill(req.Markdown)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, parsed)
	})

	ad.POST("/markdown", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var req markdownSkillRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		md, ok := resolveSkillMarkdown(req)
		if !ok {
			web.WriteSafeValidationError(c, "skill_markdown_invalid")
			return
		}
		scope := access.VisibilityScope(req.Scope)
		if scope == "" {
			scope = access.VisibilityCompany
		}
		enabled := true
		if req.Enabled != nil {
			enabled = *req.Enabled
		}
		res, err := svc.CreateMarkdownSkill(c.Request.Context(), authCtx.User.ID, scope, req.OwnerDepartmentID, req.VisibilityGrants, req.Slug, md, req.IdempotencyKey, enabled)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		if req.Featured != nil && *req.Featured {
			if updated, uErr := svc.UpdateMeta(c.Request.Context(), authCtx.User.ID, res.ID, false, map[string]any{"featured": true}); uErr == nil {
				res = updated
			}
		}
		c.JSON(http.StatusCreated, res)
	})

	ad.POST("/import", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		fh, err := c.FormFile("file")
		if err != nil {
			web.WriteSafeValidationError(c, "skill_package_invalid")
			return
		}
		f, err := fh.Open()
		if err != nil {
			web.WriteSafeValidationError(c, "skill_package_invalid")
			return
		}
		defer f.Close()
		data, err := io.ReadAll(io.LimitReader(f, skillrt.MaxSkillZipBytes+1))
		if err != nil {
			web.WriteSafeValidationError(c, "skill_package_invalid")
			return
		}
		scope := access.VisibilityScope(c.PostForm("scope"))
		if scope == "" {
			scope = access.VisibilityCompany
		}
		var deptPtr *string
		if d := c.PostForm("owner_department_id"); d != "" {
			deptPtr = &d
		}
		res, err := svc.ImportZipSkill(c.Request.Context(), authCtx.User.ID, scope, deptPtr, nil, c.PostForm("slug"), c.GetHeader("Idempotency-Key"), data)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusCreated, res)
	})

	ad.GET("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetByID(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), false)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	ad.PATCH("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		var patch map[string]any
		if err := c.ShouldBindJSON(&patch); err != nil {
			web.WriteSafeValidationError(c, "request_invalid")
			return
		}
		res, err := svc.UpdateMeta(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), false, patch)
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	ad.DELETE("/:skill_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		if err := svc.Delete(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), false); err != nil {
			web.WriteError(c, err)
			return
		}
		c.Status(http.StatusNoContent)
	})

	ad.GET("/:skill_id/versions", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
		pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
		if page < 1 {
			page = 1
		}
		if pageSize < 1 || pageSize > 100 {
			pageSize = 20
		}
		items, err := svc.ListVersions(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		if items == nil {
			items = []skill.SkillVersionDTO{}
		}
		total := len(items)
		start := (page - 1) * pageSize
		if start > total {
			start = total
		}
		end := start + pageSize
		if end > total {
			end = total
		}
		c.JSON(http.StatusOK, gin.H{
			"items":     items[start:end],
			"total":     total,
			"page":      page,
			"page_size": pageSize,
		})
	})

	ad.GET("/:skill_id/versions/:version_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		res, err := svc.GetVersion(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"), c.Param("version_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, res)
	})

	executions := r.Group("/api/v1/admin/skill-executions")
	executions.GET("/:call_id", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		record, err := svc.GetExecution(c.Request.Context(), authCtx.User.ID, c.Param("call_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.Header("Cache-Control", "no-store")
		c.JSON(http.StatusOK, gin.H{
			"id": record.ID, "run_id": record.RunID, "session_id": record.SessionID, "call_id": record.ToolCallRecordID,
			"skill_id": record.SkillID, "skill_version_id": record.SkillVersionID, "script_path": record.ScriptPath,
			"input_file_ids": json.RawMessage(record.InputFileIDs), "python_version": record.PythonVersion,
			"dependency_check": record.DependencyCheck, "status": record.Status,
			"log_available": record.LogObjectKey != nil && *record.LogObjectKey != "", "log_truncated": record.LogTruncated,
			"log_error_code": record.LogErrorCode, "error_code": record.ErrorCode, "cleanup_error_code": record.CleanupErrorCode,
			"result_artifacts": json.RawMessage(record.ResultArtifacts), "created_at": record.CreatedAt, "finished_at": record.FinishedAt,
		})
	})
	executions.GET("/:call_id/log", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		stream, err := svc.OpenExecutionLog(c.Request.Context(), authCtx.User.ID, c.Param("call_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		defer stream.Close()
		c.Header("Cache-Control", "no-store")
		c.Header("X-Content-Type-Options", "nosniff")
		c.DataFromReader(http.StatusOK, -1, "text/plain; charset=utf-8", io.LimitReader(stream, 5<<20), nil)
	})

	ad.GET("/:skill_id/executions", func(c *gin.Context) {
		authCtx, ok := filter.GetCurrentAuth(c)
		if !ok {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"detail": filter.NotAuthenticatedCode})
			return
		}
		items, err := svc.ListExecutions(c.Request.Context(), authCtx.User.ID, c.Param("skill_id"))
		if err != nil {
			web.WriteError(c, err)
			return
		}
		c.JSON(http.StatusOK, gin.H{"items": items})
	})
}
