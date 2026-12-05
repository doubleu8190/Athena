package service

import (
	"context"
	"io"
	"strings"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	secmodel "athena-golang/src/security/model"
	skillentity "athena-golang/src/skill/entity"
	skillrepository "athena-golang/src/skill/repository"
	skillmodel "athena-golang/src/skill/model"
	skillrt "athena-golang/src/skill/runtime"
	"athena-golang/src/storage"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

// SkillService 技能包导入、版本管理、权限过滤与执行日志查询服务。
type SkillService struct {
	db              *gorm.DB
	skillRepository     *skillrepository.SkillRepository
	versionRepository   *skillrepository.SkillVersionRepository
	executionRepository *skillrepository.SkillExecutionRepository
	accessService   *accservice.AccessPolicyService
	objectStorage   *storage.ObjectStorageService
}

func NewSkillService(
	db *gorm.DB,
	skillRepository *skillrepository.SkillRepository,
	versionRepository *skillrepository.SkillVersionRepository,
	executionRepository *skillrepository.SkillExecutionRepository,
	accessService *accservice.AccessPolicyService,
	objectStorage *storage.ObjectStorageService,
) *SkillService {
	return &SkillService{
		db:              db,
		skillRepository:     skillRepository,
		versionRepository:   versionRepository,
		executionRepository: executionRepository,
		accessService:   accessService,
		objectStorage:   objectStorage,
	}
}

func (s *SkillService) UserDirectory(actor *secmodel.AuthContext) (*skillmodel.SkillListResponse, error) {
	all, err := s.skillRepository.ListNotDeleted()
	if err != nil {
		return nil, err
	}
	var enabled []skillentity.SkillEntity
	for _, sk := range all {
		if sk.Enabled && sk.CurrentVersionID != nil {
			enabled = append(enabled, sk)
		}
	}
	readable, err := s.filterReadableSkills(actor.User.ID, enabled)
	if err != nil {
		return nil, err
	}
	return s.buildSkillListResponse(readable)
}

func (s *SkillService) ListAdmin(actor *secmodel.AuthContext) (*skillmodel.SkillListResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	all, err := s.skillRepository.ListNotDeleted()
	if err != nil {
		return nil, err
	}
	snap, err := s.accessService.GetUserSnapshot(actor.User.ID)
	if err != nil {
		return nil, err
	}
	var manageable []skillentity.SkillEntity
	for _, sk := range all {
		if sk.Scope == "personal" {
			continue
		}
		dept := ""
		if sk.OwnerDepartmentID != nil {
			dept = *sk.OwnerDepartmentID
		}
		if accservice.EvaluateCanManage(snap, accmodel.ResourceTypeSkill, accmodel.VisibilityScope(sk.Scope), "", dept) {
			manageable = append(manageable, sk)
		}
	}
	return s.buildSkillListResponse(manageable)
}

func (s *SkillService) ImportPackage(
	ctx context.Context,
	actor *secmodel.AuthContext,
	zipBytes []byte,
	idempotencyKey string,
	label *string,
	scopeStr string,
	ownerDeptID *string,
	grantsDTO []skillmodel.VisibilityGrantDTO,
) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	parsed, err := skillrt.ParseSkillPackage(zipBytes)
	if err != nil {
		return nil, err
	}
	if scopeStr == "" {
		scopeStr = "company"
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	deptStr := ""
	if ownerDeptID != nil {
		deptStr = *ownerDeptID
	}
	grantsIn, hasGrants, err := toSkillGrantInputs(grantsDTO)
	if err != nil {
		return nil, err
	}
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		actor.User.ID, accmodel.ResourceTypeSkill, scope, deptStr, grantsIn, hasGrants, true, nil, false,
	)
	if err != nil {
		return nil, err
	}
	request, err := newVersionRequest("import", idempotencyKey, actor.User.ID, "", common.SHA256HexBytes(zipBytes), label, scopeStr, ownerDeptID, grantsDTO)
	if err != nil {
		return nil, err
	}
	sha := common.SHA256HexBytes(zipBytes)
	skillID := common.NewID("skl")
	verID := common.NewID("sklv")
	objKey := "skills/" + sha[:2] + "/" + verID + ".zip"
	if err := s.objectStorage.PutBytes(ctx, objKey, zipBytes, "application/zip"); err != nil {
		return nil, err
	}

	now := config.NowUTC()
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	cb := actor.User.ID
	sk := &skillentity.SkillEntity{
		ID:                     skillID,
		Slug:                   parsed.Slug,
		Scope:                  resolvedVis.VisibilityScope.Value(),
		OwnerDepartmentID:      deptPtr,
		CurrentVersionID:       &verID,
		Enabled:                false,
		ScriptRequiresApproval: false,
		Format:                 "package",
		Revision:               1,
		CreatedBy:              &cb,
		CreatedAt:              now,
		UpdatedAt:              now,
	}

	ver := &skillentity.SkillVersionEntity{
		ID:            verID,
		SkillID:       skillID,
		Ordinal:       1,
		Label:         label,
		Guide:         parsed.Guide,
		Manifest:      typehandler.JSONMap(parsed.Manifest),
		ObjectKey:     &objKey,
		PackageSHA256: &sha,
		CreatedBy:     &cb,

		CreatedAt: now,
	}

	var grants []accmodel.VisibilityGrant
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := request.serialize(tx); err != nil {
			return err
		}
		existing, err := request.find(s.versionRepository.WithDB(tx))
		if err != nil {
			return err
		}
		if existing != nil {
			current, err := s.skillRepository.WithDB(tx).SelectByID(existing.SkillID)
			if err != nil {
				return err
			}
			if current == nil || current.DeletedAt != nil {
				return web.ErrNotFound("skill_not_found")
			}
			sk, ver = current, existing
			return nil
		}
		cnt, err := s.skillRepository.CountActiveBySlug(parsed.Slug, resolvedVis.VisibilityScope.Value(), "", "")
		if err != nil {
			return err
		}
		if cnt > 0 {
			return web.ErrConflict("skill_slug_conflict")
		}

		if err := request.apply(ver); err != nil {
			return err
		}
		sk.CurrentVersionID = nil

		if err := s.skillRepository.WithDB(tx).Insert(sk); err != nil {
			return err
		}
		if err := s.versionRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		sk.CurrentVersionID = &ver.ID
		if err := s.skillRepository.WithDB(tx).UpdateByID(sk); err != nil {
			return err
		}
		if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
			grants, err = s.accessService.WithDB(tx).ReplaceResourceGrants(accmodel.ResourceTypeSkill, skillID, resolvedVis.Grants)
			return err
		}
		return nil
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objKey)
		return nil, err
	}
	if ver.ID != verID {
		_ = s.objectStorage.Delete(ctx, objKey)
		grants, err = s.accessService.ListGrants(accmodel.ResourceTypeSkill, sk.ID)
		if err != nil {
			return nil, err
		}
	}
	return loadSkillDetails(s.versionRepository, sk, grants)
}

func (s *SkillService) ParseAdminMarkdown(actor *secmodel.AuthContext, filename string, raw []byte) (*skillmodel.SkillMarkdownParseResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	parsed, err := skillrt.ParseMarkdownSkill(filename, raw)
	if err != nil {
		return nil, err
	}
	return &skillmodel.SkillMarkdownParseResponse{
		Slug:        parsed.Slug,
		Name:        parsed.Name,
		Description: parsed.Description,
		Guide:       parsed.Guide,
		Warnings:    parsed.Warnings,
	}, nil
}

func (s *SkillService) CreateAdminMarkdown(actor *secmodel.AuthContext, req *skillmodel.AdminSkillMarkdownCreateRequest, idempotencyKey string) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("skill_markdown_invalid")
	}
	if err := skillrt.ValidateMarkdownContent(req.Name, req.Description, req.Guide); err != nil {
		return nil, err
	}

	scopeStr := strings.TrimSpace(req.Scope)
	if scopeStr == "" {
		scopeStr = "company"
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	deptStr := ""
	if req.OwnerDepartmentID != nil {
		deptStr = *req.OwnerDepartmentID
	}
	grantsIn, hasGrants, err := toSkillGrantInputs(req.VisibilityGrants)
	if err != nil {
		return nil, err
	}
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		actor.User.ID, accmodel.ResourceTypeSkill, scope, deptStr, grantsIn, hasGrants, true, nil, false,
	)
	if err != nil {
		return nil, err
	}
	request, err := newVersionRequest("import", idempotencyKey, actor.User.ID, "", req)
	if err != nil {
		return nil, err
	}
	now := config.NowUTC()
	skillID := common.NewID("skl")
	slug, err := resolveSkillSlug(req.Slug, req.Name, skillID)
	if err != nil {
		return nil, err
	}
	verID := common.NewID("sklv")
	cb := actor.User.ID
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	sk := &skillentity.SkillEntity{
		ID:                     skillID,
		Slug:                   slug,
		Scope:                  resolvedVis.VisibilityScope.Value(),
		OwnerDepartmentID:      deptPtr,
		CurrentVersionID:       &verID,
		Enabled:                req.Enabled == nil || *req.Enabled,
		Featured:               req.Featured,
		ScriptRequiresApproval: false,
		Format:                 "markdown",
		StarterPrompt:          req.StarterPrompt,
		Revision:               1,
		CreatedBy:              &cb,
		CreatedAt:              now,
		UpdatedAt:              now,
	}

	ver := &skillentity.SkillVersionEntity{
		ID:        verID,
		SkillID:   skillID,
		Ordinal:   1,
		Label:     req.Label,
		Guide:     req.Guide,
		Manifest:  typehandler.JSONMap{"slug": sk.Slug, "name": strings.TrimSpace(req.Name), "description": strings.TrimSpace(req.Description)},
		CreatedBy: &cb,
		CreatedAt: now,
	}
	var grants []accmodel.VisibilityGrant
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := request.serialize(tx); err != nil {
			return err
		}
		existing, err := request.find(s.versionRepository.WithDB(tx))
		if err != nil {
			return err
		}
		if existing != nil {
			current, err := s.skillRepository.WithDB(tx).SelectByID(existing.SkillID)
			if err != nil {
				return err
			}
			if current == nil || current.DeletedAt != nil {
				return web.ErrNotFound("skill_not_found")
			}
			sk, ver = current, existing
			return nil
		}
		if err := request.apply(ver); err != nil {
			return err
		}
		sk.CurrentVersionID = nil

		if err := s.skillRepository.WithDB(tx).Insert(sk); err != nil {
			return err
		}
		if err := s.versionRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		sk.CurrentVersionID = &ver.ID
		if err := s.skillRepository.WithDB(tx).UpdateByID(sk); err != nil {
			return err
		}
		if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
			grants, err = s.accessService.WithDB(tx).ReplaceResourceGrants(accmodel.ResourceTypeSkill, skillID, resolvedVis.Grants)
			return err
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	if ver.ID != verID {
		grants, err = s.accessService.ListGrants(accmodel.ResourceTypeSkill, sk.ID)
		if err != nil {
			return nil, err
		}
	}
	return loadSkillDetails(s.versionRepository, sk, grants)
}

func (s *SkillService) PublishAdminPackageVersion(
	ctx context.Context,
	actor *secmodel.AuthContext,
	skillID string,
	zipBytes []byte,
	idempotencyKey string,
	label *string,
	activate *bool,
	expectedRevision int,
) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}
	request, err := newVersionRequest("add_version", idempotencyKey, actor.User.ID, skillID, common.SHA256HexBytes(zipBytes), label, activate, expectedRevision)
	if err != nil {
		return nil, err
	}

	parsed, err := skillrt.ParseSkillPackage(zipBytes)
	if err != nil {
		return nil, err
	}
	if parsed.Slug != sk.Slug {
		return nil, web.ErrUnprocessable("skill_slug_mismatch")
	}

	sha := common.SHA256HexBytes(zipBytes)
	verID := common.NewID("sklv")
	objKey := "skills/" + sha[:2] + "/" + verID + ".zip"
	if err := s.objectStorage.PutBytes(ctx, objKey, zipBytes, "application/zip"); err != nil {
		return nil, err
	}

	now := config.NowUTC()
	cb := actor.User.ID

	shouldActivate := activate == nil || *activate

	var ver *skillentity.SkillVersionEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := request.serialize(tx); err != nil {
			return err
		}
		current, err := s.skillRepository.WithDB(tx).SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if current == nil || current.DeletedAt != nil {
			return web.ErrNotFound("skill_not_found")
		}
		sk = current
		existing, err := request.find(s.versionRepository.WithDB(tx))
		if err != nil {
			return err
		}
		if existing != nil {
			ver = existing
			return nil
		}
		if expectedRevision > 0 && sk.Revision != expectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}

		if sk.Format != "package" {
			return web.ErrUnprocessable("skill_format_mismatch")
		}

		maxOrd, err := s.versionRepository.WithDB(tx).SelectMaxOrdinal(skillID)
		if err != nil {
			return err
		}
		ver = &skillentity.SkillVersionEntity{
			ID:            verID,
			SkillID:       skillID,
			Ordinal:       maxOrd + 1,
			Label:         label,
			Guide:         parsed.Guide,
			Manifest:      typehandler.JSONMap(parsed.Manifest),
			ObjectKey:     &objKey,
			PackageSHA256: &sha,
			CreatedBy:     &cb,

			CreatedAt: now,
		}
		if err := request.apply(ver); err != nil {
			return err
		}
		if err := s.versionRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		if shouldActivate {
			sk.CurrentVersionID = &verID
		}
		sk.Format = "package"
		sk.Revision++
		sk.UpdatedAt = now
		return s.skillRepository.WithDB(tx).UpdateByID(sk)
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objKey)
		return nil, err
	}
	if ver.ID != verID {
		_ = s.objectStorage.Delete(ctx, objKey)
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeSkill, skillID)
	return loadSkillDetails(s.versionRepository, sk, grants)
}

func (s *SkillService) PublishAdminMarkdownVersion(
	actor *secmodel.AuthContext,
	skillID string,
	req *skillmodel.AdminSkillMarkdownVersionRequest,
	idempotencyKey string,
) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("skill_markdown_invalid")
	}
	if err := skillrt.ValidateMarkdownContent(req.Name, req.Description, req.Guide); err != nil {
		return nil, err
	}

	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}
	request, err := newVersionRequest("add_version", idempotencyKey, actor.User.ID, skillID, req)
	if err != nil {
		return nil, err
	}

	now := config.NowUTC()
	verID := common.NewID("sklv")
	cb := actor.User.ID

	shouldActivate := req.Activate == nil || *req.Activate

	var ver *skillentity.SkillVersionEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := request.serialize(tx); err != nil {
			return err
		}
		current, err := s.skillRepository.WithDB(tx).SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if current == nil || current.DeletedAt != nil {
			return web.ErrNotFound("skill_not_found")
		}
		sk = current
		existing, err := request.find(s.versionRepository.WithDB(tx))
		if err != nil {
			return err
		}
		if existing != nil {
			ver = existing
			return nil
		}
		if req.ExpectedRevision > 0 && sk.Revision != req.ExpectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}

		if sk.Format != "markdown" {
			return web.ErrUnprocessable("skill_format_mismatch")
		}

		maxOrd, err := s.versionRepository.WithDB(tx).SelectMaxOrdinal(skillID)
		if err != nil {
			return err
		}
		ver = &skillentity.SkillVersionEntity{
			ID:        verID,
			SkillID:   skillID,
			Ordinal:   maxOrd + 1,
			Label:     req.Label,
			Guide:     req.Guide,
			Manifest:  typehandler.JSONMap{"slug": sk.Slug, "name": strings.TrimSpace(req.Name), "description": strings.TrimSpace(req.Description)},
			CreatedBy: &cb,
			CreatedAt: now,
		}
		if err := request.apply(ver); err != nil {
			return err
		}
		if err := s.versionRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		if shouldActivate {
			sk.CurrentVersionID = &verID
		}
		sk.Revision++
		sk.UpdatedAt = now
		return s.skillRepository.WithDB(tx).UpdateByID(sk)
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeSkill, skillID)
	return loadSkillDetails(s.versionRepository, sk, grants)
}

func (s *SkillService) GetAdminDetails(actor *secmodel.AuthContext, skillID string) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeSkill, sk.ID)
	return loadSkillDetails(s.versionRepository, sk, grants)
}

func (s *SkillService) ListVersions(actor *secmodel.AuthContext, skillID string, page, pageSize int) (*skillmodel.SkillVersionListResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}
	page = max(1, page)
	pageSize = min(100, max(1, pageSize))

	rows, total, err := s.versionRepository.ListBySkillPaged(skillID, page, pageSize)
	if err != nil {
		return nil, err
	}
	items := make([]skillmodel.SkillVersionResponse, 0, len(rows))
	for i := range rows {
		items = append(items, skillmodel.SkillVersionResponseFromEntity(&rows[i]))
	}
	return &skillmodel.SkillVersionListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *SkillService) GetVersion(actor *secmodel.AuthContext, skillID, versionID string) (*skillmodel.SkillVersionResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}

	v, err := s.versionRepository.SelectByIDAndSkill(versionID, skillID)
	if err != nil {
		return nil, err
	}
	if v == nil {
		return nil, web.ErrNotFound("skill_version_not_found")
	}
	resp := skillmodel.SkillVersionResponseFromEntity(v)
	return &resp, nil
}

func (s *SkillService) ConfigureSkill(actor *secmodel.AuthContext, skillID string, req *skillmodel.SkillConfigurationRequest) (*skillmodel.SkillAdminDetailsResponse, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	var updated skillentity.SkillEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.skillRepository.WithDB(tx)
		sk, err := sm.SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
			return web.ErrNotFound("skill_not_found")
		}
		target := toSkillTarget(sk)
		if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
			return err
		}
		if req.ExpectedRevision > 0 && sk.Revision != req.ExpectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}
		if req.Enabled != nil {
			sk.Enabled = *req.Enabled
		}
		if req.ScriptRequiresApproval != nil {
			sk.ScriptRequiresApproval = *req.ScriptRequiresApproval
		}
		if req.CurrentVersionID != nil {
			version, err := s.versionRepository.WithDB(tx).SelectByIDAndSkill(*req.CurrentVersionID, skillID)
			if err != nil {
				return err
			}
			if version == nil {
				return web.ErrNotFound("skill_version_not_found")
			}
			sk.CurrentVersionID = req.CurrentVersionID
		}
		if req.VisibilityGrants != nil {
			inputs, hasGrants, err := toSkillGrantInputs(req.VisibilityGrants)
			if err != nil {
				return err
			}
			resolved, err := s.accessService.ResolveAndValidateVisibility(actor.User.ID,
				accmodel.ResourceTypeSkill, target.VisibilityScope, target.OwnerDepartmentID, inputs, hasGrants, false, &target, false)
			if err != nil {
				return err
			}
			if _, err := s.accessService.WithDB(tx).ReplaceResourceGrants(accmodel.ResourceTypeSkill, skillID, resolved.Grants); err != nil {
				return err
			}
		}
		if req.Featured != nil {
			sk.Featured = *req.Featured
		}
		if req.StarterPrompt != nil {
			sk.StarterPrompt = req.StarterPrompt
		}
		sk.Revision++
		sk.UpdatedAt = config.NowUTC()
		if err := sm.UpdateByID(sk); err != nil {
			return err
		}
		updated = *sk
		return nil
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeSkill, updated.ID)
	return loadSkillDetails(s.versionRepository, &updated, grants)
}

func (s *SkillService) DeleteAdminSkill(actor *secmodel.AuthContext, skillID string, expectedRevision int) error {
	if err := requireSkillAdmin(actor); err != nil {
		return err
	}
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.skillRepository.WithDB(tx)
		sk, err := sm.SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
			return web.ErrNotFound("skill_not_found")
		}
		target := toSkillTarget(sk)
		if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
			return err
		}
		if expectedRevision > 0 && sk.Revision != expectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}
		if sk.Scope == "company" {
			return web.ErrUnprocessable("company_skill_delete_unsupported")
		}
		now := config.NowUTC()
		sk.DeletedAt = &now
		sk.Enabled = false
		sk.Revision++
		sk.UpdatedAt = now
		if err := sm.UpdateByID(sk); err != nil {
			return err
		}
		return s.accessService.WithDB(tx).DeleteResourceGrants(accmodel.ResourceTypeSkill, skillID)
	})
	return err
}

func (s *SkillService) GetExecution(actor *secmodel.AuthContext, callID string) (*skillmodel.SkillExecutionResponse, error) {
	rec, err := s.requireManageableExecution(actor, callID)
	if err != nil {
		return nil, err
	}
	resp := skillmodel.SkillExecutionResponseFromEntity(rec)
	return &resp, nil
}

func (s *SkillService) OpenExecutionLog(ctx context.Context, actor *secmodel.AuthContext, callID string) (io.ReadCloser, error) {
	rec, err := s.requireManageableExecution(actor, callID)
	if err != nil {
		return nil, err
	}
	if rec.LogObjectKey == nil || *rec.LogObjectKey == "" {
		return nil, web.ErrNotFound("skill_execution_log_not_found")
	}
	return s.objectStorage.GetStream(ctx, *rec.LogObjectKey)
}

func (s *SkillService) requireManageableExecution(actor *secmodel.AuthContext, callID string) (*skillentity.SkillExecutionEntity, error) {
	if err := requireSkillAdmin(actor); err != nil {
		return nil, err
	}
	rec, err := s.executionRepository.SelectByToolCallRecordID(callID)
	if err != nil {
		return nil, err
	}
	if rec == nil {
		return nil, web.ErrNotFound("skill_execution_not_found")
	}
	sk, err := s.skillRepository.SelectByID(rec.SkillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope == "personal" {
		return nil, web.ErrNotFound("skill_not_found")
	}
	target := toSkillTarget(sk)
	if err := s.accessService.RequireManageable(actor.User.ID, &target, "skill_not_found"); err != nil {
		return nil, err
	}
	return rec, nil
}

func (s *SkillService) ListReadableEnabledSkillsForUser(userID string) ([]skillentity.SkillEntity, map[string]*skillentity.SkillVersionEntity, error) {
	all, err := s.skillRepository.ListNotDeleted()
	if err != nil {
		return nil, nil, err
	}
	var enabled []skillentity.SkillEntity
	for _, sk := range all {
		if sk.Enabled && sk.CurrentVersionID != nil {
			enabled = append(enabled, sk)
		}
	}
	readable, err := s.filterReadableSkills(userID, enabled)
	if err != nil {
		return nil, nil, err
	}
	var verIDs []string
	for _, sk := range readable {
		if sk.CurrentVersionID != nil {
			verIDs = append(verIDs, *sk.CurrentVersionID)
		}
	}
	vers, err := s.versionRepository.ListByIDs(verIDs)
	if err != nil {
		return nil, nil, err
	}
	verMap := map[string]*skillentity.SkillVersionEntity{}
	for i := range vers {
		verMap[vers[i].ID] = &vers[i]
	}
	return readable, verMap, nil
}

func (s *SkillService) filterReadableSkills(userID string, skills []skillentity.SkillEntity) ([]skillentity.SkillEntity, error) {
	if len(skills) == 0 {
		return nil, nil
	}
	candidates := make([]accmodel.ResourceAccessTarget, 0, len(skills))
	byID := map[string]skillentity.SkillEntity{}
	for i := range skills {
		candidates = append(candidates, toSkillTarget(&skills[i]))
		byID[skills[i].ID] = skills[i]
	}
	readable, err := s.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeSkill, candidates)
	if err != nil {
		return nil, err
	}
	out := make([]skillentity.SkillEntity, 0, len(readable))
	for _, r := range readable {
		if sk, ok := byID[r.ResourceID]; ok {
			out = append(out, sk)
		}
	}
	return out, nil
}

func (s *SkillService) buildSkillListResponse(skills []skillentity.SkillEntity) (*skillmodel.SkillListResponse, error) {
	if len(skills) == 0 {
		return &skillmodel.SkillListResponse{Items: []skillmodel.SkillSummaryResponse{}}, nil
	}
	ids := make([]string, 0, len(skills))
	var verIDs []string
	for _, sk := range skills {
		ids = append(ids, sk.ID)
		if sk.CurrentVersionID != nil {
			verIDs = append(verIDs, *sk.CurrentVersionID)
		}
	}
	grantsMap, _ := s.accessService.ListGrantsForResources(accmodel.ResourceTypeSkill, ids)
	vers, _ := s.versionRepository.ListByIDs(verIDs)
	verMap := map[string]*skillentity.SkillVersionEntity{}
	for i := range vers {
		verMap[vers[i].ID] = &vers[i]
	}
	items := make([]skillmodel.SkillSummaryResponse, 0, len(skills))
	for i := range skills {
		var cv *skillentity.SkillVersionEntity
		if skills[i].CurrentVersionID != nil {
			cv = verMap[*skills[i].CurrentVersionID]
		}
		items = append(items, buildSkillSummary(&skills[i], cv, grantsMap[skills[i].ID]))
	}
	return &skillmodel.SkillListResponse{Items: items}, nil
}

func buildSkillSummary(sk *skillentity.SkillEntity, cv *skillentity.SkillVersionEntity, grants []accmodel.VisibilityGrant) skillmodel.SkillSummaryResponse {
	if grants == nil {
		grants = []accmodel.VisibilityGrant{}
	}
	name, desc := sk.Slug, ""
	if cv != nil && cv.Manifest != nil {
		if n, ok := cv.Manifest["name"].(string); ok && n != "" {
			name = n
		}
		if d, ok := cv.Manifest["description"].(string); ok {
			desc = d
		}
	}
	var label *string
	var hasScripts bool
	var dependencyCheck map[string]any
	if cv != nil {
		label = cv.Label
		switch scripts := cv.Manifest["scripts"].(type) {
		case []any:
			hasScripts = len(scripts) > 0
		case []string:
			hasScripts = len(scripts) > 0
		}
		dependencyCheck = cv.DependencyCheck
	}
	return skillmodel.SkillSummaryResponse{
		CurrentVersionLabel: label, HasScripts: hasScripts, DependencyCheck: dependencyCheck,
		ID:                     sk.ID,
		Slug:                   sk.Slug,
		Name:                   name,
		Description:            desc,
		Scope:                  sk.Scope,
		OwnerID:                sk.OwnerID,
		OwnerDepartmentID:      sk.OwnerDepartmentID,
		VisibilityGrants:       grants,
		CurrentVersionID:       sk.CurrentVersionID,
		Enabled:                sk.Enabled,
		ScriptRequiresApproval: sk.ScriptRequiresApproval,
		Format:                 sk.Format,
		Featured:               sk.Featured,
		StarterPrompt:          sk.StarterPrompt,
		Revision:               sk.Revision,
		CreatedAt:              sk.CreatedAt,
		UpdatedAt:              sk.UpdatedAt,
	}
}

func loadSkillDetails(repository *skillrepository.SkillVersionRepository, sk *skillentity.SkillEntity, grants []accmodel.VisibilityGrant) (*skillmodel.SkillAdminDetailsResponse, error) {
	rows, err := repository.ListBySkill(sk.ID)
	if err != nil {
		return nil, err
	}
	versions := make([]skillmodel.SkillVersionResponse, 0, len(rows))
	var current *skillentity.SkillVersionEntity
	var currentVersion *skillmodel.SkillVersionResponse
	for i := range rows {
		version := skillmodel.SkillVersionResponseFromEntity(&rows[i])
		versions = append(versions, version)
		if sk.CurrentVersionID != nil && *sk.CurrentVersionID == rows[i].ID {
			current = &rows[i]
			currentVersion = &version
		}
	}
	return &skillmodel.SkillAdminDetailsResponse{
		SkillSummaryResponse: buildSkillSummary(sk, current, grants),
		CurrentVersion:       currentVersion, Versions: versions,
	}, nil
}

func toSkillTarget(sk *skillentity.SkillEntity) accmodel.ResourceAccessTarget {
	ownerID := ""
	if sk.OwnerID != nil {
		ownerID = *sk.OwnerID
	}
	deptID := ""
	if sk.OwnerDepartmentID != nil {
		deptID = *sk.OwnerDepartmentID
	}
	return accmodel.ResourceAccessTarget{
		ResourceType:      accmodel.ResourceTypeSkill,
		ResourceID:        sk.ID,
		VisibilityScope:   accmodel.VisibilityScope(sk.Scope),
		OwnerID:           ownerID,
		OwnerDepartmentID: deptID,
	}
}

func toSkillGrantInputs(dtos []skillmodel.VisibilityGrantDTO) ([]accmodel.VisibilityGrantInput, bool, error) {
	if dtos == nil {
		return nil, false, nil
	}
	out := make([]accmodel.VisibilityGrantInput, 0, len(dtos))
	for _, d := range dtos {
		tt, err := accmodel.ParseGrantTargetType(d.TargetType)
		if err != nil {
			return nil, true, web.ErrUnprocessable("visibility_grant_invalid")
		}
		out = append(out, accmodel.VisibilityGrantInput{
			TargetType:            tt,
			TargetID:              d.TargetID,
			IncludeSubdepartments: d.IncludeSubdepartments,
		})
	}
	return out, true, nil
}

func requireSkillAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || (actor.User.Role != secmodel.UserRoleSuperAdmin && actor.User.Role != secmodel.UserRoleDeptAdmin) {
		return web.ErrForbidden("admin_required")
	}
	return nil
}
