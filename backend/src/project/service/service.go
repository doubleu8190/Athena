package project

import (
	projectentity "athena-golang/src/project/entity"
	sessionentity "athena-golang/src/session/entity"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const (
	MaxProjectNameLength        = 120
	MaxProjectDescriptionLength = 500
	MaxProjectInstructionsLen   = 8000
)

// ProjectDTO 对外安全项目响应。
type ProjectDTO struct {
	ID              string    `json:"id"`
	Name            string    `json:"name"`
	Description     *string   `json:"description"`
	Instructions    *string   `json:"instructions"`
	DefaultSkillIDs []string  `json:"default_skill_ids"`
	CreatedAt       time.Time `json:"created_at"`
	UpdatedAt       time.Time `json:"updated_at"`
}

// ProjectPage 项目分页响应。
type ProjectPage struct {
	Items    []ProjectDTO `json:"items"`
	Total    int64        `json:"total"`
	Page     int          `json:"page"`
	PageSize int          `json:"page_size"`
}

// ProjectService 项目目录管理服务。
type ProjectService struct {
	db *gorm.DB
}

// NewProjectService 创建项目服务。
func NewProjectService(db *gorm.DB) *ProjectService {
	return &ProjectService{db: db}
}

func normalizeName(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || utf8.RuneCountInString(trimmed) > MaxProjectNameLength {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "project_name_invalid")
	}
	return trimmed, nil
}

func normalizeOptionalText(raw *string, maxLen int, code string) (*string, error) {
	if raw == nil {
		return nil, nil
	}
	trimmed := strings.TrimSpace(*raw)
	if trimmed == "" {
		return nil, nil
	}
	if utf8.RuneCountInString(trimmed) > maxLen {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, code)
	}
	return &trimmed, nil
}

func toProjectDTO(p projectentity.Project) ProjectDTO {
	var skillIDs []string
	if len(p.DefaultSkillIDs) > 0 {
		_ = json.Unmarshal(p.DefaultSkillIDs, &skillIDs)
	}
	if skillIDs == nil {
		skillIDs = []string{}
	}
	return ProjectDTO{
		ID:              p.ID,
		Name:            p.Name,
		Description:     p.Description,
		Instructions:    p.Instructions,
		DefaultSkillIDs: skillIDs,
		CreatedAt:       p.CreatedAt,
		UpdatedAt:       p.UpdatedAt,
	}
}

// Create 创建项目。
func (s *ProjectService) Create(ctx context.Context, ownerID, name string, description, instructions *string, defaultSkillIDs []string) (*ProjectDTO, error) {
	cleanName, err := normalizeName(name)
	if err != nil {
		return nil, err
	}
	cleanDesc, err := normalizeOptionalText(description, MaxProjectDescriptionLength, "project_description_invalid")
	if err != nil {
		return nil, err
	}
	cleanInst, err := normalizeOptionalText(instructions, MaxProjectInstructionsLen, "project_instructions_invalid")
	if err != nil {
		return nil, err
	}
	if defaultSkillIDs == nil {
		defaultSkillIDs = []string{}
	}
	skillsJSON, _ := json.Marshal(defaultSkillIDs)
	now := common.NowUTC()
	row := projectentity.Project{
		ID:              common.NewID("prj"),
		OwnerID:         ownerID,
		Name:            cleanName,
		Description:     cleanDesc,
		Instructions:    cleanInst,
		DefaultSkillIDs: common.JSONRaw(skillsJSON),
		CreatedAt:       now,
		UpdatedAt:       now,
	}
	if err := s.db.WithContext(ctx).Create(&row).Error; err != nil {
		return nil, err
	}
	dto := toProjectDTO(row)
	return &dto, nil
}

// List 分页查询当前用户未删除项目。
func (s *ProjectService) List(ctx context.Context, ownerID string, page, pageSize int) (*ProjectPage, error) {
	if page < 1 {
		page = 1
	}
	if pageSize < 1 || pageSize > 100 {
		pageSize = 20
	}
	var total int64
	q := s.db.WithContext(ctx).Model(&projectentity.Project{}).Where("owner_id = ? AND deleted_time IS NULL", ownerID)
	if err := q.Count(&total).Error; err != nil {
		return nil, err
	}
	var rows []projectentity.Project
	if err := q.Order("updated_at DESC, id DESC").Offset((page - 1) * pageSize).Limit(pageSize).Find(&rows).Error; err != nil {
		return nil, err
	}
	items := make([]ProjectDTO, 0, len(rows))
	for _, r := range rows {
		items = append(items, toProjectDTO(r))
	}
	return &ProjectPage{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

// Get 查询单个未删除项目。
func (s *ProjectService) Get(ctx context.Context, ownerID, projectID string) (*ProjectDTO, error) {
	var row projectentity.Project
	if err := s.db.WithContext(ctx).Where("id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "project_not_found")
		}
		return nil, err
	}
	dto := toProjectDTO(row)
	return &dto, nil
}

// Update 局部更新未删除项目。
func (s *ProjectService) Update(
	ctx context.Context,
	ownerID, projectID string,
	patch map[string]any,
) (*ProjectDTO, error) {
	if len(patch) == 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "project_update_invalid")
	}
	var out ProjectDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var row projectentity.Project
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).
			First(&row).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "project_not_found")
			}
			return err
		}
		updates := map[string]any{"updated_at": common.NowUTC()}
		if rawName, ok := patch["name"]; ok {
			nameStr, ok := rawName.(string)
			if !ok {
				return common.NewDomainError(http.StatusUnprocessableEntity, "project_name_invalid")
			}
			clean, err := normalizeName(nameStr)
			if err != nil {
				return err
			}
			updates["name"] = clean
		}
		if rawDesc, ok := patch["description"]; ok {
			if rawDesc == nil {
				updates["description"] = nil
			} else if str, ok := rawDesc.(string); ok {
				clean, err := normalizeOptionalText(&str, MaxProjectDescriptionLength, "project_description_invalid")
				if err != nil {
					return err
				}
				updates["description"] = clean
			} else {
				return common.NewDomainError(http.StatusUnprocessableEntity, "project_description_invalid")
			}
		}
		if rawInst, ok := patch["instructions"]; ok {
			if rawInst == nil {
				updates["instructions"] = nil
			} else if str, ok := rawInst.(string); ok {
				clean, err := normalizeOptionalText(&str, MaxProjectInstructionsLen, "project_instructions_invalid")
				if err != nil {
					return err
				}
				updates["instructions"] = clean
			} else {
				return common.NewDomainError(http.StatusUnprocessableEntity, "project_instructions_invalid")
			}
		}
		if rawSkills, ok := patch["default_skill_ids"]; ok {
			b, err := json.Marshal(rawSkills)
			if err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "project_default_skills_invalid")
			}
			var ids []string
			if err := json.Unmarshal(b, &ids); err != nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "project_default_skills_invalid")
			}
			if ids == nil {
				ids = []string{}
			}
			normB, _ := json.Marshal(ids)
			updates["default_skill_ids"] = common.JSONRaw(normB)
		}

		if err := tx.Model(&row).Updates(updates).Error; err != nil {
			return err
		}
		if err := tx.First(&row, "id = ?", row.ID).Error; err != nil {
			return err
		}
		out = toProjectDTO(row)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Delete 软删除项目；detachSessions=true 时先解绑无活跃 Run 的关联会话。
func (s *ProjectService) Delete(ctx context.Context, ownerID, projectID string, detachSessions bool) error {
	return s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var row projectentity.Project
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).
			First(&row).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "project_not_found")
			}
			return err
		}
		var sessCount int64
		if err := tx.Model(&sessionentity.Session{}).
			Where("project_id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).
			Count(&sessCount).Error; err != nil {
			return err
		}
		if sessCount > 0 {
			if !detachSessions {
				return common.NewDomainError(http.StatusConflict, "project_has_sessions")
			}
			var activeRuns int64
			if err := tx.Table("runs").
				Joins("JOIN sessions ON sessions.id = runs.session_id").
				Where("sessions.project_id = ? AND sessions.owner_id = ? AND sessions.deleted_time IS NULL AND runs.status IN ?",
					projectID, ownerID, []string{"queued", "running", "waiting_input", "waiting_approval", "cancelling"}).
				Count(&activeRuns).Error; err != nil {
				return err
			}
			if activeRuns > 0 {
				return common.NewDomainError(http.StatusConflict, "session_has_active_run")
			}
			if err := tx.Model(&sessionentity.Session{}).
				Where("project_id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).
				Updates(map[string]any{"project_id": nil, "updated_at": common.NowUTC()}).Error; err != nil {
				return err
			}
		}
		now := common.NowUTC()
		return tx.Model(&row).Updates(map[string]any{
			"deleted_time": now,
			"updated_at":   now,
		}).Error
	})
}
