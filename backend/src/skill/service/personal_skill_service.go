package service

import (
	"strings"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	secmodel "athena-golang/src/security/model"
	skillentity "athena-golang/src/skill/entity"
	skillrepository "athena-golang/src/skill/repository"
	skillmodel "athena-golang/src/skill/model"
	skillrt "athena-golang/src/skill/runtime"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

// PersonalSkillService 对应 PersonalSkillService.java，管理用户个人 Markdown 技能。
type PersonalSkillService struct {
	db            *gorm.DB
	skillRepository   *skillrepository.SkillRepository
	versionRepository *skillrepository.SkillVersionRepository
}

func NewPersonalSkillService(
	db *gorm.DB,
	skillRepository *skillrepository.SkillRepository,
	versionRepository *skillrepository.SkillVersionRepository,
) *PersonalSkillService {
	return &PersonalSkillService{
		db:            db,
		skillRepository:   skillRepository,
		versionRepository: versionRepository,
	}
}

func (s *PersonalSkillService) ListPersonal(actor *secmodel.AuthContext) (*skillmodel.SkillListResponse, error) {
	rows, err := s.skillRepository.ListPersonalByOwner(actor.User.ID)
	if err != nil {
		return nil, err
	}
	var verIDs []string
	for _, r := range rows {
		if r.CurrentVersionID != nil {
			verIDs = append(verIDs, *r.CurrentVersionID)
		}
	}
	vers, _ := s.versionRepository.ListByIDs(verIDs)
	verMap := map[string]*skillentity.SkillVersionEntity{}
	for i := range vers {
		verMap[vers[i].ID] = &vers[i]
	}
	items := make([]skillmodel.SkillSummaryResponse, 0, len(rows))
	for i := range rows {
		var cv *skillentity.SkillVersionEntity
		if rows[i].CurrentVersionID != nil {
			cv = verMap[*rows[i].CurrentVersionID]
		}
		items = append(items, buildSkillSummary(&rows[i], cv, nil))
	}
	return &skillmodel.SkillListResponse{Items: items}, nil
}

func (s *PersonalSkillService) ParsePersonalDocument(filename string, raw []byte) (*skillmodel.SkillMarkdownParseResponse, error) {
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

func (s *PersonalSkillService) CreatePersonal(actor *secmodel.AuthContext, req *skillmodel.SkillPersonalCreateRequest, idempotencyKey string) (*skillmodel.SkillAdminDetailsResponse, error) {
	if req == nil {
		return nil, web.ErrUnprocessable("skill_markdown_invalid")
	}
	if err := skillrt.ValidateMarkdownContent(req.Name, req.Description, req.Guide); err != nil {
		return nil, err
	}

	ownerID := actor.User.ID
	request, err := newVersionRequest("personal_create", idempotencyKey, ownerID, "", req)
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
	sk := &skillentity.SkillEntity{
		ID:               skillID,
		Slug:             slug,
		Scope:            "personal",
		OwnerID:          &ownerID,
		CurrentVersionID: &verID,
		Enabled:          true,
		Format:           "markdown",
		StarterPrompt:    req.StarterPrompt,
		Revision:         1,
		CreatedBy:        &ownerID,
		CreatedAt:        now,
		UpdatedAt:        now,
	}

	ver := &skillentity.SkillVersionEntity{
		ID:        verID,
		SkillID:   skillID,
		Ordinal:   1,
		Guide:     req.Guide,
		Manifest:  typehandler.JSONMap{"slug": sk.Slug, "name": strings.TrimSpace(req.Name), "description": strings.TrimSpace(req.Description)},
		CreatedBy: &ownerID,
		CreatedAt: now,
	}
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
		cnt, err := s.skillRepository.CountActiveBySlug(slug, "personal", ownerID, "")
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
		return s.skillRepository.WithDB(tx).UpdateByID(sk)
	})
	if err != nil {
		return nil, err
	}
	return loadSkillDetails(s.versionRepository, sk, nil)
}

func (s *PersonalSkillService) GetPersonal(actor *secmodel.AuthContext, skillID string) (*skillmodel.SkillAdminDetailsResponse, error) {
	sk, err := s.skillRepository.SelectByID(skillID)
	if err != nil {
		return nil, err
	}
	if sk == nil || sk.DeletedAt != nil || sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actor.User.ID {
		return nil, web.ErrNotFound("skill_not_found")
	}
	return loadSkillDetails(s.versionRepository, sk, nil)
}

func (s *PersonalSkillService) PublishPersonalVersion(actor *secmodel.AuthContext, skillID string, req *skillmodel.SkillPersonalVersionRequest, idempotencyKey string) (*skillmodel.SkillAdminDetailsResponse, error) {
	if req == nil {
		return nil, web.ErrUnprocessable("skill_markdown_invalid")
	}
	if err := skillrt.ValidateMarkdownContent(req.Name, req.Description, req.Guide); err != nil {
		return nil, err
	}

	request, err := newVersionRequest("personal_publish", idempotencyKey, actor.User.ID, skillID, req)
	if err != nil {
		return nil, err
	}
	var updated skillentity.SkillEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.skillRepository.WithDB(tx)
		vm := s.versionRepository.WithDB(tx)
		sk, err := sm.SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if sk == nil || sk.DeletedAt != nil || sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actor.User.ID {
			return web.ErrNotFound("skill_not_found")
		}
		existing, err := request.find(vm)
		if err != nil {
			return err
		}
		if existing != nil {
			updated = *sk
			return nil
		}
		if req.ExpectedRevision > 0 && sk.Revision != req.ExpectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}
		maxOrd, err := vm.SelectMaxOrdinal(skillID)
		if err != nil {
			return err
		}
		now := config.NowUTC()
		verID := common.NewID("sklv")
		cb := actor.User.ID

		ver := skillentity.SkillVersionEntity{
			ID:        verID,
			SkillID:   skillID,
			Ordinal:   maxOrd + 1,
			Label:     req.Label,
			Guide:     req.Guide,
			Manifest:  typehandler.JSONMap{"slug": sk.Slug, "name": strings.TrimSpace(req.Name), "description": strings.TrimSpace(req.Description)},
			CreatedBy: &cb,
			CreatedAt: now,
		}
		if err := request.apply(&ver); err != nil {
			return err
		}
		if err := vm.Insert(&ver); err != nil {
			return err
		}
		sk.CurrentVersionID = &verID
		sk.Revision++
		sk.UpdatedAt = now
		if err := sm.UpdateByID(sk); err != nil {
			return err
		}
		updated = *sk
		return nil
	})
	if err != nil {
		return nil, err
	}
	return loadSkillDetails(s.versionRepository, &updated, nil)
}

func (s *PersonalSkillService) TogglePersonal(actor *secmodel.AuthContext, skillID string, req *skillmodel.SkillPersonalToggleRequest) (*skillmodel.SkillAdminDetailsResponse, error) {
	var updated skillentity.SkillEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.skillRepository.WithDB(tx)
		sk, err := sm.SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if sk == nil || sk.DeletedAt != nil || sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actor.User.ID {
			return web.ErrNotFound("skill_not_found")
		}
		if req.ExpectedRevision > 0 && sk.Revision != req.ExpectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}
		if req.Enabled != nil {
			sk.Enabled = *req.Enabled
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
	return loadSkillDetails(s.versionRepository, &updated, nil)
}

func (s *PersonalSkillService) DeletePersonal(actor *secmodel.AuthContext, skillID string, expectedRevision int) error {
	return s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.skillRepository.WithDB(tx)
		sk, err := sm.SelectByIDForUpdate(skillID)
		if err != nil {
			return err
		}
		if sk == nil || sk.DeletedAt != nil || sk.Scope != "personal" || sk.OwnerID == nil || *sk.OwnerID != actor.User.ID {
			return web.ErrNotFound("skill_not_found")
		}
		if expectedRevision > 0 && sk.Revision != expectedRevision {
			return web.ErrConflict("skill_revision_conflict")
		}
		now := config.NowUTC()
		sk.DeletedAt = &now
		sk.Enabled = false
		sk.Revision++
		sk.UpdatedAt = now
		return sm.UpdateByID(sk)
	})
}
