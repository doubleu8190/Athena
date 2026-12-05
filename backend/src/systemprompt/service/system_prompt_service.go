package service

import (
	"strings"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	"athena-golang/src/config"
	orgrepository "athena-golang/src/org/repository"
	secmodel "athena-golang/src/security/model"
	spentity "athena-golang/src/systemprompt/entity"
	sprepository "athena-golang/src/systemprompt/repository"
	spmodel "athena-golang/src/systemprompt/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const MaxPageSize = 100

// SystemPromptService 管理员系统提示词版本管理应用服务。
type SystemPromptService struct {
	db                *gorm.DB
	versionRepository     *sprepository.SystemPromptVersionRepository
	settingRepository     *sprepository.SystemPromptSettingRepository
	authSessionRepository *authrepository.AuthSessionRepository
	userRepository        *orgrepository.UserRepository
}

func NewSystemPromptService(
	db *gorm.DB,
	versionRepository *sprepository.SystemPromptVersionRepository,
	settingRepository *sprepository.SystemPromptSettingRepository,
	authSessionRepository *authrepository.AuthSessionRepository,
	userRepository *orgrepository.UserRepository,
) *SystemPromptService {
	return &SystemPromptService{
		db:                db,
		versionRepository:     versionRepository,
		settingRepository:     settingRepository,
		authSessionRepository: authSessionRepository,
		userRepository:        userRepository,
	}
}

func (s *SystemPromptService) GetCurrent(actor *secmodel.AuthContext, kind string) (*spmodel.SystemPromptVersionResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	return s.GetCurrentInternal(kind)
}

func (s *SystemPromptService) GetCurrentInternal(kind string) (*spmodel.SystemPromptVersionResponse, error) {
	validKind, err := normalizeKind(kind)
	if err != nil {
		return nil, err
	}
	setting, err := s.settingRepository.SelectByKind(validKind)
	if err != nil {
		return nil, err
	}
	if setting == nil {
		return nil, web.ErrServiceUnavailable("system_prompt_unavailable")
	}
	version, err := s.versionRepository.SelectByIDAndKind(setting.CurrentVersionID, validKind)
	if err != nil {
		return nil, err
	}
	if version == nil {
		return nil, web.ErrServiceUnavailable("system_prompt_unavailable")
	}
	resp := spmodel.VersionResponseFromEntity(version)
	return &resp, nil
}

func (s *SystemPromptService) ListVersions(actor *secmodel.AuthContext, kind string, page, pageSize int) (*spmodel.SystemPromptVersionListResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	validKind, err := normalizeKind(kind)
	if err != nil {
		return nil, err
	}
	if page < 1 || pageSize < 1 || pageSize > MaxPageSize {
		return nil, web.ErrUnprocessable("system_prompt_page_invalid")
	}
	rows, total, err := s.versionRepository.ListByKindPaged(validKind, page, pageSize)
	if err != nil {
		return nil, err
	}
	items := make([]spmodel.SystemPromptVersionSummary, 0, len(rows))
	for i := range rows {
		items = append(items, spmodel.VersionSummaryFromEntity(&rows[i]))
	}
	return &spmodel.SystemPromptVersionListResponse{
		Items:    items,
		Page:     page,
		PageSize: pageSize,
		Total:    total,
	}, nil
}

func (s *SystemPromptService) GetVersion(actor *secmodel.AuthContext, kind, versionID string) (*spmodel.SystemPromptVersionResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	validKind, err := normalizeKind(kind)
	if err != nil {
		return nil, err
	}
	if err := validateVersionID(versionID); err != nil {
		return nil, err
	}
	v, err := s.versionRepository.SelectByIDAndKind(versionID, validKind)
	if err != nil {
		return nil, err
	}
	if v == nil {
		return nil, web.ErrNotFound("system_prompt_not_found")
	}
	resp := spmodel.VersionResponseFromEntity(v)
	return &resp, nil
}

func (s *SystemPromptService) Save(actor *secmodel.AuthContext, kind string, req spmodel.SystemPromptSaveRequest) (*spmodel.SystemPromptVersionResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	validKind, err := normalizeKind(kind)
	if err != nil {
		return nil, err
	}
	if req.Content == nil {
		return nil, web.ErrUnprocessable("system_prompt_invalid")
	}
	if err := validateContent(*req.Content); err != nil {
		return nil, err
	}
	if err := validateVersionID(req.ExpectedCurrentVersionID); err != nil {
		return nil, err
	}

	var result spmodel.SystemPromptVersionResponse
	err = s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.settingRepository.WithDB(tx)
		vm := s.versionRepository.WithDB(tx)
		setting, err := sm.SelectByKindForUpdate(validKind)
		if err != nil {
			return err
		}
		if setting == nil {
			return web.ErrServiceUnavailable("system_prompt_unavailable")
		}
		current, err := vm.SelectByIDAndKind(setting.CurrentVersionID, validKind)
		if err != nil {
			return err
		}
		if current == nil {
			return web.ErrServiceUnavailable("system_prompt_unavailable")
		}
		if setting.CurrentVersionID != req.ExpectedCurrentVersionID {
			return web.ErrConflict("system_prompt_version_conflict")
		}
		if current.Content == *req.Content {
			result = spmodel.VersionResponseFromEntity(current)
			return nil
		}
		res, err := insertAndSwitch(vm, sm, validKind, *req.Content, actor.User.ID, nil)
		if err != nil {
			return err
		}
		result = res
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &result, nil
}

func (s *SystemPromptService) Restore(actor *secmodel.AuthContext, kind string, req spmodel.SystemPromptRestoreRequest) (*spmodel.SystemPromptVersionResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	validKind, err := normalizeKind(kind)
	if err != nil {
		return nil, err
	}
	if err := validateVersionID(req.SourceVersionID); err != nil {
		return nil, err
	}
	if err := validateVersionID(req.ExpectedCurrentVersionID); err != nil {
		return nil, err
	}

	var result spmodel.SystemPromptVersionResponse
	err = s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.settingRepository.WithDB(tx)
		vm := s.versionRepository.WithDB(tx)
		setting, err := sm.SelectByKindForUpdate(validKind)
		if err != nil {
			return err
		}
		if setting == nil {
			return web.ErrServiceUnavailable("system_prompt_unavailable")
		}
		current, err := vm.SelectByIDAndKind(setting.CurrentVersionID, validKind)
		if err != nil {
			return err
		}
		if current == nil {
			return web.ErrServiceUnavailable("system_prompt_unavailable")
		}
		if setting.CurrentVersionID != req.ExpectedCurrentVersionID {
			return web.ErrConflict("system_prompt_version_conflict")
		}
		source, err := vm.SelectByIDAndKind(req.SourceVersionID, validKind)
		if err != nil {
			return err
		}
		if source == nil {
			return web.ErrNotFound("system_prompt_not_found")
		}
		srcID := source.ID
		res, err := insertAndSwitch(vm, sm, validKind, source.Content, actor.User.ID, &srcID)
		if err != nil {
			return err
		}
		result = res
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &result, nil
}

func insertAndSwitch(
	vm *sprepository.SystemPromptVersionRepository,
	sm *sprepository.SystemPromptSettingRepository,
	kind, content, createdBy string,
	restoredFrom *string,
) (spmodel.SystemPromptVersionResponse, error) {
	cb := createdBy
	e := &spentity.SystemPromptVersionEntity{
		ID:                    common.NewID("sysp"),
		Kind:                  kind,
		Content:               content,
		CreatedBy:             &cb,
		CreatedAt:             config.NowUTC(),
		RestoredFromVersionID: restoredFrom,
	}
	if err := vm.Insert(e); err != nil {
		return spmodel.SystemPromptVersionResponse{}, err
	}
	if err := sm.UpdateCurrentVersionID(kind, e.ID); err != nil {
		return spmodel.SystemPromptVersionResponse{}, err
	}
	return spmodel.VersionResponseFromEntity(e), nil
}

func (s *SystemPromptService) requireSuperAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return web.ErrForbidden("admin_required")
	}
	sess, err := s.authSessionRepository.SelectActiveByIDAndUser(actor.SessionID, actor.User.ID, config.NowUTC())
	if err != nil {
		return err
	}
	if sess == nil {
		return web.ErrForbidden("admin_required")
	}
	user, err := s.userRepository.SelectActiveByID(actor.User.ID)
	if err != nil {
		return err
	}
	if user == nil || user.Role != secmodel.UserRoleSuperAdmin.Value() {
		return web.ErrForbidden("admin_required")
	}
	return nil
}

func normalizeKind(kind string) (string, error) {
	if kind != "main" && kind != "compression" {
		return "", web.ErrUnprocessable("system_prompt_invalid")
	}
	return kind, nil
}

func validateContent(content string) error {
	if strings.TrimSpace(content) == "" || len([]rune(content)) > spmodel.MaxSystemPromptContentCharacters {
		return web.ErrUnprocessable("system_prompt_invalid")
	}
	return nil
}

func validateVersionID(versionID string) error {
	if versionID == "" || len(versionID) > 128 {
		return web.ErrUnprocessable("system_prompt_version_invalid")
	}
	return nil
}
