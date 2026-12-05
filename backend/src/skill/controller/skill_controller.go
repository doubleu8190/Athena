package controller

import (
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"strconv"

	"athena-golang/src/security/filter"
	skillmodel "athena-golang/src/skill/model"
	skillservice "athena-golang/src/skill/service"
	"athena-golang/src/web"

	"github.com/gin-gonic/gin"
)

type SkillController struct {
	skillService         *skillservice.SkillService
	personalSkillService *skillservice.PersonalSkillService
}

func NewSkillController(skillService *skillservice.SkillService, personalSkillService *skillservice.PersonalSkillService) *SkillController {
	return &SkillController{
		skillService:         skillService,
		personalSkillService: personalSkillService,
	}
}

func (ctl *SkillController) RegisterRoutes(r gin.IRoutes) {
	r.GET("/api/v1/skills", ctl.ListSkills)
	r.GET("/api/v1/me/skills", ctl.ListPersonalSkills)
	r.POST("/api/v1/me/skills/parse", ctl.ParsePersonalMarkdown)
	r.POST("/api/v1/me/skills", ctl.CreatePersonalSkill)
	r.GET("/api/v1/me/skills/:skill_id", ctl.GetPersonalSkill)
	r.POST("/api/v1/me/skills/:skill_id/versions", ctl.PublishPersonalVersion)
	r.PATCH("/api/v1/me/skills/:skill_id", ctl.TogglePersonalSkill)
	r.DELETE("/api/v1/me/skills/:skill_id", ctl.DeletePersonalSkill)

	r.GET("/api/v1/admin/skills", ctl.ListAdminSkills)
	r.POST("/api/v1/admin/skills/import", ctl.ImportSkillPackage)
	r.POST("/api/v1/admin/skills/parse-markdown", ctl.ParseAdminMarkdown)
	r.POST("/api/v1/admin/skills/markdown", ctl.CreateAdminMarkdown)
	r.GET("/api/v1/admin/skills/:skill_id", ctl.GetAdminSkill)
	r.POST("/api/v1/admin/skills/:skill_id/versions", ctl.PublishAdminPackageVersion)
	r.POST("/api/v1/admin/skills/:skill_id/versions/markdown", ctl.PublishAdminMarkdownVersion)
	r.GET("/api/v1/admin/skills/:skill_id/versions", ctl.ListAdminVersions)
	r.GET("/api/v1/admin/skills/:skill_id/versions/:version_id", ctl.GetAdminVersion)
	r.PATCH("/api/v1/admin/skills/:skill_id", ctl.ConfigureAdminSkill)
	r.DELETE("/api/v1/admin/skills/:skill_id", ctl.DeleteAdminSkill)

	r.GET("/api/v1/admin/skill-executions/:call_id", ctl.GetExecution)
	r.GET("/api/v1/admin/skill-executions/:call_id/log", ctl.GetExecutionLog)
}

func (ctl *SkillController) ListSkills(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.UserDirectory(auth)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) ListPersonalSkills(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.personalSkillService.ListPersonal(auth)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) ParsePersonalMarkdown(c *gin.Context) {
	if _, err := filter.RequireAuth(c); err != nil {
		web.WriteError(c, err)
		return
	}
	fh, err := c.FormFile("file")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	raw, err := readMultipartBytes(fh)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.personalSkillService.ParsePersonalDocument(fh.Filename, raw)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) CreatePersonalSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.SkillPersonalCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.personalSkillService.CreatePersonal(auth, &body, c.GetHeader("Idempotency-Key"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) GetPersonalSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.personalSkillService.GetPersonal(auth, c.Param("skill_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) PublishPersonalVersion(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.SkillPersonalVersionRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.personalSkillService.PublishPersonalVersion(auth, c.Param("skill_id"), &body, c.GetHeader("Idempotency-Key"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) TogglePersonalSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.SkillPersonalToggleRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.personalSkillService.TogglePersonal(auth, c.Param("skill_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) DeletePersonalSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	rev, _ := strconv.Atoi(c.Query("expected_revision"))
	if err := ctl.personalSkillService.DeletePersonal(auth, c.Param("skill_id"), rev); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *SkillController) ListAdminSkills(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.ListAdmin(auth)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) ImportSkillPackage(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	fh, err := c.FormFile("package")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	raw, err := readMultipartBytes(fh)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var labelPtr, deptPtr *string
	if l := c.PostForm("label"); l != "" {
		labelPtr = &l
	}
	if d := c.PostForm("owner_department_id"); d != "" {
		deptPtr = &d
	}
	scope := c.DefaultPostForm("scope", "company")
	var grants []skillmodel.VisibilityGrantDTO
	if rawGrants := c.PostForm("visibility_grants"); rawGrants != "" {
		if err := json.Unmarshal([]byte(rawGrants), &grants); err != nil {
			web.WriteError(c, web.ErrUnprocessable("visibility_grants_invalid"))
			return
		}
	}
	res, err := ctl.skillService.ImportPackage(c.Request.Context(), auth, raw, c.GetHeader("Idempotency-Key"), labelPtr, scope, deptPtr, grants)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) ParseAdminMarkdown(c *gin.Context) {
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
	raw, err := readMultipartBytes(fh)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.ParseAdminMarkdown(auth, fh.Filename, raw)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) CreateAdminMarkdown(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.AdminSkillMarkdownCreateRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.skillService.CreateAdminMarkdown(auth, &body, c.GetHeader("Idempotency-Key"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) GetAdminSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.GetAdminDetails(auth, c.Param("skill_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) PublishAdminPackageVersion(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	fh, err := c.FormFile("package")
	if err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	raw, err := readMultipartBytes(fh)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var label *string
	if v := c.DefaultPostForm("label", c.Query("label")); v != "" {
		label = &v
	}
	var activate *bool
	if v := c.DefaultPostForm("activate", c.Query("activate")); v != "" {
		b, err := strconv.ParseBool(v)
		if err == nil {
			activate = &b
		}
	}
	expectedRev, _ := strconv.Atoi(c.PostForm("expected_revision"))
	res, err := ctl.skillService.PublishAdminPackageVersion(c.Request.Context(), auth, c.Param("skill_id"), raw, c.GetHeader("Idempotency-Key"), label, activate, expectedRev)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) PublishAdminMarkdownVersion(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.AdminSkillMarkdownVersionRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.skillService.PublishAdminMarkdownVersion(auth, c.Param("skill_id"), &body, c.GetHeader("Idempotency-Key"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusCreated, res)
}

func (ctl *SkillController) ListAdminVersions(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	page, _ := strconv.Atoi(c.DefaultQuery("page", "1"))
	pageSize, _ := strconv.Atoi(c.DefaultQuery("page_size", "20"))
	res, err := ctl.skillService.ListVersions(auth, c.Param("skill_id"), page, pageSize)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) GetAdminVersion(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.GetVersion(auth, c.Param("skill_id"), c.Param("version_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) ConfigureAdminSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	var body skillmodel.SkillConfigurationRequest
	if err := c.ShouldBindJSON(&body); err != nil {
		filter.WriteUploadRequestError(c, err)
		return
	}
	res, err := ctl.skillService.ConfigureSkill(auth, c.Param("skill_id"), &body)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) DeleteAdminSkill(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	rev, _ := strconv.Atoi(c.Query("expected_revision"))
	if err := ctl.skillService.DeleteAdminSkill(auth, c.Param("skill_id"), rev); err != nil {
		web.WriteError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (ctl *SkillController) GetExecution(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	res, err := ctl.skillService.GetExecution(auth, c.Param("call_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	c.JSON(http.StatusOK, res)
}

func (ctl *SkillController) GetExecutionLog(c *gin.Context) {
	auth, err := filter.RequireAuth(c)
	if err != nil {
		web.WriteError(c, err)
		return
	}
	rc, err := ctl.skillService.OpenExecutionLog(c.Request.Context(), auth, c.Param("call_id"))
	if err != nil {
		web.WriteError(c, err)
		return
	}
	defer rc.Close()
	c.Header("Content-Type", "text/plain; charset=utf-8")
	c.Header("X-Content-Type-Options", "nosniff")
	c.Header("Cache-Control", "private, no-store")
	c.Status(http.StatusOK)
	_, _ = io.Copy(c.Writer, rc)
}

func readMultipartBytes(fh *multipart.FileHeader) ([]byte, error) {
	if fh == nil {
		return nil, web.ErrUnprocessable("upload_empty")
	}
	f, err := fh.Open()
	if err != nil {
		return nil, web.ErrServiceUnavailable("file_storage_unavailable")
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 26*1024*1024))
	if err != nil {
		return nil, web.ErrServiceUnavailable("file_storage_unavailable")
	}
	return data, nil
}
