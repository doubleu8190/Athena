package skill

import (
	accessentity "athena-golang/src/access/entity"
	skillentity "athena-golang/src/skill/entity"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"

	"gorm.io/gorm"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/skill/runtime"
	"athena-golang/src/storage"
)

// SkillDirectoryItem 普通用户可见的技能目录条目。
type SkillDirectoryItem struct {
	ID                     string                        `json:"id"`
	Slug                   string                        `json:"slug"`
	Scope                  string                        `json:"scope"`
	Name                   string                        `json:"name"`
	Description            string                        `json:"description"`
	Guide                  string                        `json:"guide,omitempty"`
	CurrentVersionID       *string                       `json:"current_version_id"`
	CurrentVersionLabel    *string                       `json:"current_version_label"`
	Enabled                bool                          `json:"enabled"`
	ScriptRequiresApproval bool                          `json:"script_requires_approval"`
	Revision               int                           `json:"revision"`
	UpdatedAt              time.Time                     `json:"updated_at"`
	DependencyCheck        map[string]any                `json:"dependency_check"`
	OwnerDepartmentID      *string                       `json:"owner_department_id"`
	VisibilityGrants       []access.VisibilityGrantInput `json:"visibility_grants"`
	Format                 string                        `json:"format"`
	HasScripts             bool                          `json:"has_scripts"`
	Featured               bool                          `json:"featured"`
	StarterPrompt          *string                       `json:"starter_prompt"`
}

// SkillAdminDTO 管理员/个人技能详情。
type SkillAdminDTO struct {
	ID                     string                        `json:"id"`
	Slug                   string                        `json:"slug"`
	Scope                  string                        `json:"scope"`
	Name                   string                        `json:"name"`
	Description            string                        `json:"description"`
	OwnerID                *string                       `json:"owner_id"`
	OwnerDepartmentID      *string                       `json:"owner_department_id"`
	VisibilityGrants       []access.VisibilityGrantInput `json:"visibility_grants"`
	CurrentVersionID       *string                       `json:"current_version_id"`
	CurrentVersionLabel    *string                       `json:"current_version_label"`
	Enabled                bool                          `json:"enabled"`
	ScriptRequiresApproval bool                          `json:"script_requires_approval"`
	Format                 string                        `json:"format"`
	HasScripts             bool                          `json:"has_scripts"`
	Featured               bool                          `json:"featured"`
	StarterPrompt          *string                       `json:"starter_prompt"`
	Revision               int                           `json:"revision"`
	Guide                  string                        `json:"guide"`
	Manifest               map[string]any                `json:"manifest"`
	DependencyCheck        map[string]any                `json:"dependency_check"`
	Versions               []SkillVersionDTO             `json:"versions,omitempty"`
	CreatedAt              time.Time                     `json:"created_at"`
	UpdatedAt              time.Time                     `json:"updated_at"`
}

// SkillVersionDTO 技能版本详情（对齐 SkillVersionResponse）。
type SkillVersionDTO struct {
	ID              string         `json:"id"`
	SkillID         string         `json:"skill_id"`
	Ordinal         int            `json:"ordinal"`
	Label           string         `json:"label"`
	Slug            string         `json:"slug"`
	Name            string         `json:"name"`
	Description     string         `json:"description"`
	Guide           string         `json:"guide"`
	Dependencies    []string       `json:"dependencies"`
	DependencyCheck map[string]any `json:"dependency_check"`
	Scripts         []any          `json:"scripts"`
	Files           []any          `json:"files"`
	PackageSHA256   string         `json:"package_sha256"`
	CreatedAt       time.Time      `json:"created_at"`
}

// SkillService 统一技能管理服务（公司/部门/个人三层隔离）。
type SkillService struct {
	db     *gorm.DB
	store  *storage.Client
	access *access.AccessPolicyService
}

// NewSkillService 创建技能服务。
func NewSkillService(db *gorm.DB, store *storage.Client, accessSvc *access.AccessPolicyService) *SkillService {
	return &SkillService{db: db, store: store, access: accessSvc}
}

func normalizeDependencyCheck(raw common.JSONMap, ts time.Time) map[string]any {
	if raw != nil {
		if _, hasItems := raw["items"]; hasItems {
			return map[string]any(raw)
		}
	}
	return map[string]any{
		"status":                "satisfied",
		"python_version":        "3.12",
		"python_implementation": "CPython",
		"checked_at":            ts,
		"items":                 []any{},
	}
}

func toVersionDTO(s skillentity.Skill, v skillentity.SkillVersion) SkillVersionDTO {
	name := s.Slug
	desc := ""
	if v.Manifest != nil {
		if n, ok := v.Manifest["name"].(string); ok && strings.TrimSpace(n) != "" {
			name = n
		}
		if d, ok := v.Manifest["description"].(string); ok {
			desc = d
		}
	}
	var deps []string
	if len(v.DependencyRequirements) > 0 {
		_ = json.Unmarshal(v.DependencyRequirements, &deps)
	}
	if deps == nil {
		deps = []string{}
	}
	scripts := []any{}
	if v.Manifest != nil {
		if rawScripts, ok := v.Manifest["scripts"].([]any); ok && rawScripts != nil {
			scripts = rawScripts
		}
	}
	files := []any{}
	if v.Manifest != nil {
		if rawFiles, ok := v.Manifest["files"].([]any); ok && rawFiles != nil {
			files = rawFiles
		}
	}
	return SkillVersionDTO{
		ID:              v.ID,
		SkillID:         v.SkillID,
		Ordinal:         v.Ordinal,
		Label:           v.Label,
		Slug:            s.Slug,
		Name:            name,
		Description:     desc,
		Guide:           v.Guide,
		Dependencies:    deps,
		DependencyCheck: normalizeDependencyCheck(v.DependencyCheck, v.CreatedAt),
		Scripts:         scripts,
		Files:           files,
		PackageSHA256:   v.PackageSHA256,
		CreatedAt:       v.CreatedAt,
	}
}

func toAdminSkillDTO(s skillentity.Skill, v *skillentity.SkillVersion, grants []access.VisibilityGrantInput) SkillAdminDTO {
	guide := ""
	name := s.Slug
	desc := ""
	var verLabel *string
	manifest := map[string]any{}
	depCheck := normalizeDependencyCheck(nil, s.UpdatedAt)
	if v != nil {
		guide = v.Guide
		if v.Label != "" {
			l := v.Label
			verLabel = &l
		}
		if v.Manifest != nil {
			manifest = map[string]any(v.Manifest)
			if n, ok := manifest["name"].(string); ok && strings.TrimSpace(n) != "" {
				name = n
			}
			if d, ok := manifest["description"].(string); ok {
				desc = d
			}
		}
		depCheck = normalizeDependencyCheck(v.DependencyCheck, v.CreatedAt)
	}
	if grants == nil {
		grants = []access.VisibilityGrantInput{}
	}
	return SkillAdminDTO{
		ID:                     s.ID,
		Slug:                   s.Slug,
		Scope:                  s.Scope,
		Name:                   name,
		Description:            desc,
		OwnerID:                s.OwnerID,
		OwnerDepartmentID:      s.OwnerDepartmentID,
		VisibilityGrants:       grants,
		CurrentVersionID:       s.CurrentVersionID,
		CurrentVersionLabel:    verLabel,
		Enabled:                s.Enabled,
		ScriptRequiresApproval: s.ScriptRequiresApproval,
		Format:                 s.Format,
		HasScripts:             s.Format == "package",
		Featured:               s.Featured,
		StarterPrompt:          s.StarterPrompt,
		Revision:               s.Revision,
		Guide:                  guide,
		Manifest:               manifest,
		DependencyCheck:        depCheck,
		CreatedAt:              s.CreatedAt,
		UpdatedAt:              s.UpdatedAt,
	}
}

func (s *SkillService) loadVersion(ctx context.Context, versionID *string) *skillentity.SkillVersion {
	if versionID == nil || *versionID == "" {
		return nil
	}
	var v skillentity.SkillVersion
	if err := s.db.WithContext(ctx).First(&v, "id = ?", *versionID).Error; err != nil {
		return nil
	}
	return &v
}

func (s *SkillService) loadGrants(ctx context.Context, skillID string) []access.VisibilityGrantInput {
	var rows []accessentity.ResourceVisibilityGrant
	if err := s.db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(access.ResourceSkill), skillID).
		Find(&rows).Error; err != nil {
		return nil
	}
	out := make([]access.VisibilityGrantInput, 0, len(rows))
	for _, r := range rows {
		out = append(out, access.VisibilityGrantInput{
			TargetType:            access.GrantTargetType(r.TargetType),
			TargetID:              r.TargetID,
			IncludeSubdepartments: r.IncludeSubdepartments,
		})
	}
	return out
}

// ListUserDirectory 返回当前用户有读权限且已启用的技能目录。
func (s *SkillService) ListUserDirectory(ctx context.Context, userID string) ([]SkillDirectoryItem, error) {
	snap, err := s.access.GetUserSnapshot(ctx, userID)
	if err != nil {
		return nil, err
	}
	var rows []skillentity.Skill
	if err := s.db.WithContext(ctx).
		Where("deleted_at IS NULL AND enabled = true AND current_version_id IS NOT NULL").
		Order("featured DESC, updated_at DESC").
		Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]SkillDirectoryItem, 0)
	for _, sk := range rows {
		ok, err := s.access.CanReadTarget(ctx, userID, access.ResourceAccessTarget{
			ResourceType:      access.ResourceSkill,
			ResourceID:        sk.ID,
			VisibilityScope:   access.VisibilityScope(sk.Scope),
			OwnerID:           sk.OwnerID,
			OwnerDepartmentID: sk.OwnerDepartmentID,
		}, snap)
		if err != nil {
			return nil, err
		}
		if !ok {
			continue
		}
		ver := s.loadVersion(ctx, sk.CurrentVersionID)
		name := sk.Slug
		desc := ""
		guide := ""
		var verLabel *string
		depCheck := normalizeDependencyCheck(nil, sk.UpdatedAt)
		if ver != nil {
			guide = ver.Guide
			if ver.Label != "" {
				l := ver.Label
				verLabel = &l
			}
			if n, ok := ver.Manifest["name"].(string); ok && n != "" {
				name = n
			}
			if d, ok := ver.Manifest["description"].(string); ok {
				desc = d
			}
			depCheck = normalizeDependencyCheck(ver.DependencyCheck, ver.CreatedAt)
		}
		grants := s.loadGrants(ctx, sk.ID)
		if grants == nil {
			grants = []access.VisibilityGrantInput{}
		}
		out = append(out, SkillDirectoryItem{
			ID:                     sk.ID,
			Slug:                   sk.Slug,
			Scope:                  sk.Scope,
			Name:                   name,
			Description:            desc,
			Guide:                  guide,
			CurrentVersionID:       sk.CurrentVersionID,
			CurrentVersionLabel:    verLabel,
			Enabled:                sk.Enabled,
			ScriptRequiresApproval: sk.ScriptRequiresApproval,
			Revision:               sk.Revision,
			UpdatedAt:              sk.UpdatedAt,
			DependencyCheck:        depCheck,
			OwnerDepartmentID:      sk.OwnerDepartmentID,
			VisibilityGrants:       grants,
			Format:                 sk.Format,
			HasScripts:             sk.Format == "package",
			Featured:               sk.Featured,
			StarterPrompt:          sk.StarterPrompt,
		})
	}
	return out, nil
}

// ListPersonal 列出当前用户个人 Markdown Skills。
func (s *SkillService) ListPersonal(ctx context.Context, userID string) ([]SkillAdminDTO, error) {
	var rows []skillentity.Skill
	if err := s.db.WithContext(ctx).
		Where("scope = 'personal' AND owner_id = ? AND deleted_at IS NULL", userID).
		Order("updated_at DESC, id DESC").
		Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]SkillAdminDTO, 0, len(rows))
	for _, r := range rows {
		v := s.loadVersion(ctx, r.CurrentVersionID)
		out = append(out, toAdminSkillDTO(r, v, nil))
	}
	return out, nil
}

// CreateMarkdownSkill 创建个人或企业/部门 Markdown Skill。
func (s *SkillService) CreateMarkdownSkill(
	ctx context.Context,
	actorID string,
	scope access.VisibilityScope,
	ownerDeptID *string,
	grants []access.VisibilityGrantInput,
	slug, markdown, idempotencyKey string,
	enabled bool,
) (*SkillAdminDTO, error) {
	parsed, err := skillrt.ParseMarkdownSkill(markdown)
	if err != nil {
		return nil, err
	}
	finalSlug := strings.TrimSpace(slug)
	if finalSlug == "" {
		finalSlug = parsed.Slug
	}
	if finalSlug == "" {
		finalSlug = common.NewID("sk")
	}

	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	var ownerIDPtr *string
	if scope == access.VisibilityPersonal {
		ownerIDPtr = &actorID
	}
	normDept, normGrants, err := s.access.ValidateAndNormalizeVisibility(ctx, access.ResourceSkill, scope, ownerDeptID, grants)
	if err != nil {
		return nil, err
	}
	if !access.EvaluateCanManage(snap, access.ResourceSkill, scope, ownerIDPtr, normDept) {
		return nil, common.NewDomainError(http.StatusForbidden, "admin_required")
	}

	var dupCount int64
	dupQ := s.db.WithContext(ctx).Model(&skillentity.Skill{}).Where("slug = ? AND scope = ? AND deleted_at IS NULL", finalSlug, string(scope))
	if scope == access.VisibilityPersonal {
		dupQ = dupQ.Where("owner_id = ?", actorID)
	}
	if err := dupQ.Count(&dupCount).Error; err != nil {
		return nil, err
	}
	if dupCount > 0 {
		return nil, common.NewDomainError(http.StatusConflict, "skill_slug_conflict")
	}

	sum := sha256.Sum256([]byte(markdown))
	shaHex := hex.EncodeToString(sum[:])
	if idempotencyKey == "" {
		idempotencyKey = common.NewID("idem")
	}

	now := common.NowUTC()
	skillID := common.NewID("skill")
	verID := common.NewID("skv")

	sk := skillentity.Skill{
		ID:                skillID,
		Slug:              finalSlug,
		Scope:             string(scope),
		OwnerID:           ownerIDPtr,
		OwnerDepartmentID: normDept,
		CurrentVersionID:  nil,
		Enabled:           enabled,
		Format:            "markdown",
		StarterPrompt:     parsed.StarterPrompt,
		Revision:          1,
		CreatedBy:         &actorID,
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	reqOp := "import"
	if scope == access.VisibilityPersonal {
		reqOp = "personal_create"
	}
	ver := skillentity.SkillVersion{
		ID:                     verID,
		SkillID:                skillID,
		Ordinal:                1,
		Label:                  "v1",
		Guide:                  parsed.Guide,
		Manifest:               common.JSONMap(parsed.Manifest),
		PackageSHA256:          shaHex,
		DependencyRequirements: common.JSONRaw("[]"),
		DependencyCheck:        common.JSONMap{"ok": true},
		CreatedBy:              &actorID,
		RequestOperation:       reqOp,
		IdempotencyKey:         idempotencyKey,
		RequestFingerprint:     shaHex,
		CreatedAt:              now,
	}

	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Create(&sk).Error; err != nil {
			return err
		}
		if err := tx.Create(&ver).Error; err != nil {
			return err
		}
		if err := tx.Model(&sk).Update("current_version_id", verID).Error; err != nil {
			return err
		}
		sk.CurrentVersionID = &verID
		return s.access.ReplaceResourceGrants(ctx, tx, access.ResourceSkill, skillID, normGrants)
	})
	if err != nil {
		return nil, err
	}
	dto := toAdminSkillDTO(sk, &ver, normGrants)
	return &dto, nil
}

// ImportZipSkill 导入企业/部门级 Zip 脚本技能包。
func (s *SkillService) ImportZipSkill(
	ctx context.Context,
	actorID string,
	scope access.VisibilityScope,
	ownerDeptID *string,
	grants []access.VisibilityGrantInput,
	slug, idempotencyKey string,
	zipBytes []byte,
) (*SkillAdminDTO, error) {
	if scope == access.VisibilityPersonal {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_visibility_scope")
	}
	inspected, err := skillrt.ValidateAndInspectZip(zipBytes)
	if err != nil {
		return nil, err
	}
	finalSlug := strings.TrimSpace(slug)
	if finalSlug == "" {
		finalSlug = inspected.Slug
	}
	if finalSlug == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "skill_slug_required")
	}

	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	normDept, normGrants, err := s.access.ValidateAndNormalizeVisibility(ctx, access.ResourceSkill, scope, ownerDeptID, grants)
	if err != nil {
		return nil, err
	}
	if !access.EvaluateCanManage(snap, access.ResourceSkill, scope, nil, normDept) {
		return nil, common.NewDomainError(http.StatusForbidden, "admin_required")
	}

	var dupCount int64
	if err := s.db.WithContext(ctx).Model(&skillentity.Skill{}).
		Where("slug = ? AND scope = ? AND deleted_at IS NULL", finalSlug, string(scope)).
		Count(&dupCount).Error; err != nil {
		return nil, err
	}
	if dupCount > 0 {
		return nil, common.NewDomainError(http.StatusConflict, "skill_slug_conflict")
	}

	skillID := common.NewID("skill")
	verID := common.NewID("skv")
	objKey := fmt.Sprintf("skills/%s/%s.zip", skillID, verID)
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	if err := s.store.PutBytes(ctx, objKey, zipBytes, "application/zip"); err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}

	reqsJSON, _ := json.Marshal(inspected.Requirements)
	if len(reqsJSON) == 0 {
		reqsJSON = []byte("[]")
	}
	if idempotencyKey == "" {
		idempotencyKey = common.NewID("idem")
	}

	now := common.NowUTC()
	sk := skillentity.Skill{
		ID:                skillID,
		Slug:              finalSlug,
		Scope:             string(scope),
		OwnerDepartmentID: normDept,
		CurrentVersionID:  nil,
		Enabled:           true,
		Format:            "package",
		Revision:          1,
		CreatedBy:         &actorID,
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	ver := skillentity.SkillVersion{
		ID:                     verID,
		SkillID:                skillID,
		Ordinal:                1,
		Label:                  "v1",
		Guide:                  inspected.Guide,
		Manifest:               common.JSONMap(inspected.Manifest),
		ObjectKey:              &objKey,
		PackageSHA256:          inspected.SHA256,
		DependencyRequirements: common.JSONRaw(reqsJSON),
		DependencyCheck:        common.JSONMap{"ok": true},
		CreatedBy:              &actorID,
		RequestOperation:       "import",
		IdempotencyKey:         idempotencyKey,
		RequestFingerprint:     inspected.SHA256,
		CreatedAt:              now,
	}

	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Create(&sk).Error; err != nil {
			return err
		}
		if err := tx.Create(&ver).Error; err != nil {
			return err
		}
		if err := tx.Model(&sk).Update("current_version_id", verID).Error; err != nil {
			return err
		}
		sk.CurrentVersionID = &verID
		return s.access.ReplaceResourceGrants(ctx, tx, access.ResourceSkill, skillID, normGrants)
	})
	if err != nil {
		_ = s.store.DeleteObject(ctx, objKey)
		return nil, err
	}
	dto := toAdminSkillDTO(sk, &ver, normGrants)
	return &dto, nil
}

// ListAdmin 列出当前管理员可管辖的技能（超管全局，部门管理员仅管辖部门）。
func (s *SkillService) ListAdmin(ctx context.Context, actorID string) ([]SkillAdminDTO, error) {
	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	if snap == nil || !snap.IsActive || (snap.Role != "super_admin" && snap.Role != "dept_admin") {
		return nil, common.NewDomainError(http.StatusForbidden, "admin_required")
	}

	var rows []skillentity.Skill
	if err := s.db.WithContext(ctx).
		Where("scope IN ('company', 'department') AND deleted_at IS NULL").
		Order("updated_at DESC, id DESC").
		Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]SkillAdminDTO, 0)
	for _, r := range rows {
		if !access.EvaluateCanManage(snap, access.ResourceSkill, access.VisibilityScope(r.Scope), r.OwnerID, r.OwnerDepartmentID) {
			continue
		}
		v := s.loadVersion(ctx, r.CurrentVersionID)
		grants := s.loadGrants(ctx, r.ID)
		out = append(out, toAdminSkillDTO(r, v, grants))
	}
	return out, nil
}

// GetByID 按权限获取单个技能详情。
func (s *SkillService) GetByID(ctx context.Context, actorID, skillID string, personalOnly bool) (*SkillAdminDTO, error) {
	var sk skillentity.Skill
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", skillID).First(&sk).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "skill_not_found")
		}
		return nil, err
	}
	if personalOnly && (sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actorID) {
		return nil, common.NewDomainError(http.StatusNotFound, "skill_not_found")
	}
	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	if !access.EvaluateCanManage(snap, access.ResourceSkill, access.VisibilityScope(sk.Scope), sk.OwnerID, sk.OwnerDepartmentID) {
		return nil, common.NewDomainError(http.StatusForbidden, "admin_required")
	}
	v := s.loadVersion(ctx, sk.CurrentVersionID)
	grants := s.loadGrants(ctx, sk.ID)
	dto := toAdminSkillDTO(sk, v, grants)
	if !personalOnly {
		var verRows []skillentity.SkillVersion
		if err := s.db.WithContext(ctx).Where("skill_id = ?", skillID).Order("ordinal DESC").Find(&verRows).Error; err == nil {
			vers := make([]SkillVersionDTO, 0, len(verRows))
			for _, vr := range verRows {
				vers = append(vers, toVersionDTO(sk, vr))
			}
			dto.Versions = vers
		} else {
			dto.Versions = []SkillVersionDTO{}
		}
	}
	return &dto, nil
}

// Delete 软删除技能。
func (s *SkillService) Delete(ctx context.Context, actorID, skillID string, personalOnly bool) error {
	var sk skillentity.Skill
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", skillID).First(&sk).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return common.NewDomainError(http.StatusNotFound, "skill_not_found")
		}
		return err
	}
	if personalOnly && (sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actorID) {
		return common.NewDomainError(http.StatusNotFound, "skill_not_found")
	}
	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return err
	}
	if !access.EvaluateCanManage(snap, access.ResourceSkill, access.VisibilityScope(sk.Scope), sk.OwnerID, sk.OwnerDepartmentID) {
		return common.NewDomainError(http.StatusForbidden, "admin_required")
	}
	now := common.NowUTC()
	return s.db.WithContext(ctx).Model(&sk).Updates(map[string]any{
		"deleted_at": now,
		"enabled":    false,
		"updated_at": now,
	}).Error
}

// UpdateMeta 更新技能启停、精选或审批设置。
func (s *SkillService) UpdateMeta(ctx context.Context, actorID, skillID string, personalOnly bool, patch map[string]any) (*SkillAdminDTO, error) {
	var sk skillentity.Skill
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_at IS NULL", skillID).First(&sk).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "skill_not_found")
		}
		return nil, err
	}
	if personalOnly && (sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actorID) {
		return nil, common.NewDomainError(http.StatusNotFound, "skill_not_found")
	}
	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	if !access.EvaluateCanManage(snap, access.ResourceSkill, access.VisibilityScope(sk.Scope), sk.OwnerID, sk.OwnerDepartmentID) {
		return nil, common.NewDomainError(http.StatusForbidden, "admin_required")
	}

	updates := map[string]any{
		"revision":   sk.Revision + 1,
		"updated_at": common.NowUTC(),
	}
	for _, k := range []string{"enabled", "featured", "script_requires_approval", "starter_prompt"} {
		if v, ok := patch[k]; ok {
			updates[k] = v
		}
	}
	if err := s.db.WithContext(ctx).Model(&sk).Updates(updates).Error; err != nil {
		return nil, err
	}
	return s.GetByID(ctx, actorID, skillID, personalOnly)
}

// ListVersions 列出技能历史版本。
func (s *SkillService) ListVersions(ctx context.Context, actorID, skillID string) ([]SkillVersionDTO, error) {
	if _, err := s.GetByID(ctx, actorID, skillID, false); err != nil {
		return nil, err
	}
	var sk skillentity.Skill
	if err := s.db.WithContext(ctx).First(&sk, "id = ? AND deleted_at IS NULL", skillID).Error; err != nil {
		return nil, err
	}
	var rows []skillentity.SkillVersion
	if err := s.db.WithContext(ctx).Where("skill_id = ?", skillID).Order("ordinal DESC").Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]SkillVersionDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toVersionDTO(sk, r))
	}
	return out, nil
}

// GetVersion 获取技能单个版本详情。
func (s *SkillService) GetVersion(ctx context.Context, actorID, skillID, versionID string) (*SkillVersionDTO, error) {
	if _, err := s.GetByID(ctx, actorID, skillID, false); err != nil {
		return nil, err
	}
	var sk skillentity.Skill
	if err := s.db.WithContext(ctx).First(&sk, "id = ? AND deleted_at IS NULL", skillID).Error; err != nil {
		return nil, err
	}
	var row skillentity.SkillVersion
	if err := s.db.WithContext(ctx).Where("id = ? AND skill_id = ?", versionID, skillID).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "skill_version_not_found")
		}
		return nil, err
	}
	dto := toVersionDTO(sk, row)
	return &dto, nil
}

// ListExecutions 列出技能脚本执行审计日志。
func (s *SkillService) ListExecutions(ctx context.Context, actorID, skillID string) ([]skillentity.SkillExecution, error) {
	if _, err := s.GetByID(ctx, actorID, skillID, false); err != nil {
		return nil, err
	}
	var rows []skillentity.SkillExecution
	if err := s.db.WithContext(ctx).Where("skill_id = ?", skillID).Order("created_at DESC").Limit(100).Find(&rows).Error; err != nil {
		return nil, err
	}
	return rows, nil
}
