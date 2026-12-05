package service

import (
	"strings"
	"unicode"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	projentity "athena-golang/src/project/entity"
	projrepository "athena-golang/src/project/repository"
	projmodel "athena-golang/src/project/model"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const (
	MaxProjectNameLength         = 120
	MaxProjectDescriptionLength  = 500
	MaxProjectInstructionsLength = 8000
	MaxProjectDefaultSkills      = 20
	MaxSkillIDLength             = 128
	MaxPageSize                  = 100
)

type ProjectService struct {
	db            *gorm.DB
	projectRepository *projrepository.ProjectRepository
	sessionRepository *sessrepository.SessionRepository
}

func NewProjectService(
	db *gorm.DB,
	projectRepository *projrepository.ProjectRepository,
	sessionRepository *sessrepository.SessionRepository,
) *ProjectService {
	return &ProjectService{
		db:            db,
		projectRepository: projectRepository,
		sessionRepository: sessionRepository,
	}
}

func (s *ProjectService) Create(ownerID string, req *projmodel.ProjectCreateRequest) (*projmodel.ProjectResponse, error) {
	owner := strings.TrimSpace(ownerID)
	if owner == "" || req == nil {
		return nil, web.ErrUnprocessable("project_name_invalid")
	}
	name, err := normalizeName(req.Name)
	if err != nil {
		return nil, err
	}
	desc, err := normalizeDescription(req.Description)
	if err != nil {
		return nil, err
	}
	inst, err := normalizeInstructions(req.Instructions)
	if err != nil {
		return nil, err
	}
	skills, err := normalizeDefaultSkillIDs(req.DefaultSkillIDs)
	if err != nil {
		return nil, err
	}
	now := config.NowUTC()
	e := &projentity.ProjectEntity{
		ID:              common.NewID("proj"),
		OwnerID:         owner,
		Name:            name,
		Description:     desc,
		Instructions:    inst,
		DefaultSkillIDs: typehandler.StringList(skills),
		CreatedAt:       now,
		UpdatedAt:       now,
	}
	if err := s.projectRepository.Insert(e); err != nil {
		return nil, err
	}
	resp := projmodel.ProjectResponseFromEntity(e)
	return &resp, nil
}

func (s *ProjectService) Get(ownerID, projectID string) (*projmodel.ProjectResponse, error) {
	row, err := s.projectRepository.SelectActiveByIDAndOwner(projectID, strings.TrimSpace(ownerID))
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("project_not_found")
	}
	resp := projmodel.ProjectResponseFromEntity(row)
	return &resp, nil
}

func (s *ProjectService) List(ownerID string, page, pageSize int) (*projmodel.ProjectListResponse, error) {
	if page < 1 || pageSize < 1 || pageSize > MaxPageSize {
		return nil, web.ErrUnprocessable("invalid_pagination")
	}
	rows, total, err := s.projectRepository.ListActiveByOwnerPaged(strings.TrimSpace(ownerID), page, pageSize)
	if err != nil {
		return nil, err
	}
	items := make([]projmodel.ProjectResponse, 0, len(rows))
	for i := range rows {
		items = append(items, projmodel.ProjectResponseFromEntity(&rows[i]))
	}
	return &projmodel.ProjectListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *ProjectService) Update(ownerID, projectID string, req *projmodel.ProjectUpdateRequest) (*projmodel.ProjectResponse, error) {
	if req == nil || !req.HasAnyField() {
		return nil, web.ErrUnprocessable("project_update_invalid")
	}
	owner := strings.TrimSpace(ownerID)
	var normName string
	var normDesc, normInst *string
	var normSkills []string
	var err error
	if req.HasName {
		normName, err = normalizeName(req.Name)
		if err != nil {
			return nil, err
		}
	}
	if req.HasDescription {
		normDesc, err = normalizeDescription(req.Description)
		if err != nil {
			return nil, err
		}
	}
	if req.HasInstructions {
		normInst, err = normalizeInstructions(req.Instructions)
		if err != nil {
			return nil, err
		}
	}
	if req.HasDefaultSkillIDs {
		normSkills, err = normalizeDefaultSkillIDs(req.DefaultSkillIDs)
		if err != nil {
			return nil, err
		}
	}
	var updated projentity.ProjectEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		pm := s.projectRepository.WithDB(tx)
		existing, err := pm.SelectByIDAndOwnerForUpdate(projectID, owner)
		if err != nil {
			return err
		}
		if existing == nil || existing.DeletedTime != nil {
			return web.ErrNotFound("project_not_found")
		}
		if req.HasName {
			existing.Name = normName
		}
		if req.HasDescription {
			existing.Description = normDesc
		}
		if req.HasInstructions {
			existing.Instructions = normInst
		}
		if req.HasDefaultSkillIDs {
			existing.DefaultSkillIDs = typehandler.StringList(normSkills)
		} else if existing.DefaultSkillIDs == nil {
			existing.DefaultSkillIDs = typehandler.StringList{}
		}
		existing.UpdatedAt = config.NowUTC()
		if err := pm.UpdateProjectFields(existing); err != nil {
			return err
		}
		updated = *existing
		return nil
	})
	if err != nil {
		return nil, err
	}
	resp := projmodel.ProjectResponseFromEntity(&updated)
	return &resp, nil
}

func (s *ProjectService) Delete(ownerID, projectID string, detachSessions bool) error {
	owner := strings.TrimSpace(ownerID)
	return s.db.Transaction(func(tx *gorm.DB) error {
		pm := s.projectRepository.WithDB(tx)
		sm := s.sessionRepository.WithDB(tx)
		locked, err := pm.SelectByIDAndOwnerForUpdate(projectID, owner)
		if err != nil {
			return err
		}
		if locked == nil {
			return web.ErrNotFound("project_not_found")
		}
		if locked.DeletedTime != nil {
			return nil
		}
		if detachSessions {
			boundIDs, err := sm.SelectActiveSessionIDsByProjectForUpdate(owner, projectID)
			if err != nil {
				return err
			}
			if len(boundIDs) > 0 {
				activeRuns, err := sm.CountActiveRunsBySessionIDs(boundIDs)
				if err != nil {
					return err
				}
				if activeRuns > 0 {
					return web.ErrConflict("session_has_active_run")
				}
				if err := sm.DetachProjectSessions(owner, projectID); err != nil {
					return err
				}
			}
		} else {
			hasActive, err := sm.HasActiveSessionForProject(owner, projectID)
			if err != nil {
				return err
			}
			if hasActive {
				return web.ErrConflict("project_has_sessions")
			}
		}
		if err := pm.DeleteProjectKnowledgeBindings(projectID, owner); err != nil {
			return err
		}
		return pm.SoftDelete(projectID, owner, config.NowUTC())
	})
}

func normalizeName(name *string) (string, error) {
	if name == nil || containsControlChar(*name, false) {
		return "", web.ErrUnprocessable("project_name_invalid")
	}
	n := strings.TrimSpace(*name)
	if n == "" || len([]rune(n)) > MaxProjectNameLength {
		return "", web.ErrUnprocessable("project_name_invalid")
	}
	return n, nil
}

func normalizeDescription(desc *string) (*string, error) {
	if desc == nil {
		return nil, nil
	}
	if containsControlChar(*desc, false) {
		return nil, web.ErrUnprocessable("project_description_invalid")
	}
	n := strings.TrimSpace(*desc)
	if n == "" {
		return nil, nil
	}
	if len([]rune(n)) > MaxProjectDescriptionLength {
		return nil, web.ErrUnprocessable("project_description_invalid")
	}
	return &n, nil
}

func normalizeInstructions(inst *string) (*string, error) {
	if inst == nil {
		return nil, nil
	}
	if containsControlChar(*inst, true) {
		return nil, web.ErrUnprocessable("project_instructions_invalid")
	}
	n := strings.TrimSpace(*inst)
	if n == "" {
		return nil, nil
	}
	if len([]rune(n)) > MaxProjectInstructionsLength {
		return nil, web.ErrUnprocessable("project_instructions_invalid")
	}
	return &n, nil
}

func normalizeDefaultSkillIDs(values []string) ([]string, error) {
	if len(values) == 0 {
		return []string{}, nil
	}
	if len(values) > MaxProjectDefaultSkills {
		return nil, web.ErrUnprocessable("project_default_skill_ids_invalid")
	}
	seen := map[string]bool{}
	out := make([]string, 0, len(values))
	for _, v := range values {
		if containsControlChar(v, false) {
			return nil, web.ErrUnprocessable("project_default_skill_ids_invalid")
		}
		c := strings.TrimSpace(v)
		if c == "" || len(c) > MaxSkillIDLength {
			return nil, web.ErrUnprocessable("project_default_skill_ids_invalid")
		}
		if !seen[c] {
			seen[c] = true
			out = append(out, c)
		}
	}
	return out, nil
}

func containsControlChar(value string, allowWhitespaceControls bool) bool {
	for _, r := range value {
		if unicode.IsControl(r) {
			if allowWhitespaceControls && (r == '\n' || r == '\r' || r == '\t') {
				continue
			}
			return true
		}
	}
	return false
}
