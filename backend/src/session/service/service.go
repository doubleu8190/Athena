package session

import (
	projectentity "athena-golang/src/project/entity"
	sessionentity "athena-golang/src/session/entity"
	"context"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const MaxSessionTitleLength = 120

// SessionDTO 对外安全会话响应。
type SessionDTO struct {
	ID                  string    `json:"id"`
	Title               *string   `json:"title"`
	ProjectID           *string   `json:"project_id"`
	LastMessageSequence int64     `json:"last_message_sequence"`
	CreatedAt           time.Time `json:"created_at"`
	UpdatedAt           time.Time `json:"updated_at"`
}

// SessionPage 会话分页响应。
type SessionPage struct {
	Items    []SessionDTO `json:"items"`
	Total    int64        `json:"total"`
	Page     int          `json:"page"`
	PageSize int          `json:"page_size"`
}

// SessionService 会话目录管理服务。
type SessionService struct {
	db *gorm.DB
}

// NewSessionService 创建会话服务。
func NewSessionService(db *gorm.DB) *SessionService {
	return &SessionService{db: db}
}

func normalizeTitle(raw *string) (*string, error) {
	if raw == nil {
		return nil, nil
	}
	trimmed := strings.TrimSpace(*raw)
	if trimmed == "" {
		return nil, nil
	}
	if utf8.RuneCountInString(trimmed) > MaxSessionTitleLength {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "session_title_invalid")
	}
	return &trimmed, nil
}

func toSessionDTO(s sessionentity.Session) SessionDTO {
	return SessionDTO{
		ID:                  s.ID,
		Title:               s.Title,
		ProjectID:           s.ProjectID,
		LastMessageSequence: s.LastMessageSequence,
		CreatedAt:           s.CreatedAt,
		UpdatedAt:           s.UpdatedAt,
	}
}

// Create 创建可绑定项目或无项目归属的会话。
func (s *SessionService) Create(ctx context.Context, ownerID string, title, projectID *string) (*SessionDTO, error) {
	cleanTitle, err := normalizeTitle(title)
	if err != nil {
		return nil, err
	}
	var cleanProjectID *string
	if projectID != nil && strings.TrimSpace(*projectID) != "" {
		pid := strings.TrimSpace(*projectID)
		var count int64
		if err := s.db.WithContext(ctx).Model(&projectentity.Project{}).
			Where("id = ? AND owner_id = ? AND deleted_time IS NULL", pid, ownerID).
			Count(&count).Error; err != nil {
			return nil, err
		}
		if count == 0 {
			return nil, common.NewDomainError(http.StatusNotFound, "project_not_found")
		}
		cleanProjectID = &pid
	}

	now := common.NowUTC()
	row := sessionentity.Session{
		ID:                  common.NewID("ses"),
		OwnerID:             ownerID,
		Title:               cleanTitle,
		ProjectID:           cleanProjectID,
		LastMessageSequence: 0,
		CreatedAt:           now,
		UpdatedAt:           now,
	}
	if err := s.db.WithContext(ctx).Create(&row).Error; err != nil {
		return nil, err
	}
	dto := toSessionDTO(row)
	return &dto, nil
}

// List 分页查询当前用户未删除会话，支持按 project_id / unbound / 标题关键词筛选。
func (s *SessionService) List(ctx context.Context, ownerID string, page, pageSize int, projectID string, unbound bool, query string) (*SessionPage, error) {
	if projectID != "" && unbound {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "invalid_session_filter")
	}
	if page < 1 {
		page = 1
	}
	if pageSize < 1 || pageSize > 100 {
		pageSize = 20
	}

	q := s.db.WithContext(ctx).Model(&sessionentity.Session{}).Where("owner_id = ? AND deleted_time IS NULL", ownerID)
	if projectID != "" {
		q = q.Where("project_id = ?", projectID)
	} else if unbound {
		q = q.Where("project_id IS NULL")
	}
	if trimmedQ := strings.TrimSpace(query); trimmedQ != "" {
		q = q.Where("title ILIKE ?", "%"+trimmedQ+"%")
	}

	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, err
	}
	var rows []sessionentity.Session
	if err := q.Order("updated_at DESC, id DESC").Offset((page - 1) * pageSize).Limit(pageSize).Find(&rows).Error; err != nil {
		return nil, err
	}
	items := make([]SessionDTO, 0, len(rows))
	for _, r := range rows {
		items = append(items, toSessionDTO(r))
	}
	return &SessionPage{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

// Get 查询单个未删除会话。
func (s *SessionService) Get(ctx context.Context, ownerID, sessionID string) (*SessionDTO, error) {
	var row sessionentity.Session
	if err := s.db.WithContext(ctx).Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, ownerID).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "session_not_found")
		}
		return nil, err
	}
	dto := toSessionDTO(row)
	return &dto, nil
}

// Update 修改会话标题或首条消息前的项目归属。
func (s *SessionService) Update(ctx context.Context, ownerID, sessionID string, patch map[string]any) (*SessionDTO, error) {
	if len(patch) == 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "session_update_invalid")
	}
	var out SessionDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var row sessionentity.Session
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, ownerID).
			First(&row).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "session_not_found")
			}
			return err
		}

		updates := map[string]any{"updated_at": common.NowUTC()}
		if rawTitle, ok := patch["title"]; ok {
			if rawTitle == nil {
				updates["title"] = nil
			} else if str, ok := rawTitle.(string); ok {
				clean, err := normalizeTitle(&str)
				if err != nil {
					return err
				}
				updates["title"] = clean
			} else {
				return common.NewDomainError(http.StatusUnprocessableEntity, "session_title_invalid")
			}
		}
		if rawProj, ok := patch["project_id"]; ok {
			if row.LastMessageSequence > 0 {
				return common.NewDomainError(http.StatusUnprocessableEntity, "session_update_invalid")
			}
			if rawProj == nil {
				updates["project_id"] = nil
			} else if pid, ok := rawProj.(string); ok {
				pid = strings.TrimSpace(pid)
				if pid == "" {
					updates["project_id"] = nil
				} else {
					var count int64
					if err := tx.Model(&projectentity.Project{}).
						Where("id = ? AND owner_id = ? AND deleted_time IS NULL", pid, ownerID).
						Count(&count).Error; err != nil {
						return err
					}
					if count == 0 {
						return common.NewDomainError(http.StatusNotFound, "project_not_found")
					}
					updates["project_id"] = pid
				}
			} else {
				return common.NewDomainError(http.StatusUnprocessableEntity, "session_update_invalid")
			}
		}

		if err := tx.Model(&row).Updates(updates).Error; err != nil {
			return err
		}
		if err := tx.First(&row, "id = ?", row.ID).Error; err != nil {
			return err
		}
		out = toSessionDTO(row)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Delete 软删除会话（同用户重复删除保持幂等）。
func (s *SessionService) Delete(ctx context.Context, ownerID, sessionID string) error {
	now := common.NowUTC()
	var row sessionentity.Session
	if err := s.db.WithContext(ctx).Where("id = ? AND owner_id = ?", sessionID, ownerID).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return common.NewDomainError(http.StatusNotFound, "session_not_found")
		}
		return err
	}
	if row.DeletedTime != nil {
		return nil
	}
	return s.db.WithContext(ctx).Model(&row).Updates(map[string]any{
		"deleted_time": now,
		"updated_at":   now,
	}).Error
}
