package preference

import (
	orgentity "athena-golang/src/org/entity"
	preferenceentity "athena-golang/src/preference/entity"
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

const (
	MaxCustomInstructionsLength = 2000
	MaxUserMemoryContentLength  = 500
	MaxUserMemories             = 50
)

// WorkProfileDTO 个人工作偏好输出。
type WorkProfileDTO struct {
	CustomInstructions string    `json:"custom_instructions"`
	MemoryEnabled      bool      `json:"memory_enabled"`
	UpdatedAt          time.Time `json:"updated_at"`
}

// MemoryDTO 单条显式记忆输出。
type MemoryDTO struct {
	ID        string    `json:"id"`
	Content   string    `json:"content"`
	Source    string    `json:"source"`
	CreatedAt time.Time `json:"created_at"`
	UpdatedAt time.Time `json:"updated_at"`
}

// MemoryListDTO 显式记忆列表输出。
type MemoryListDTO struct {
	Items []MemoryDTO `json:"items"`
	Total int         `json:"total"`
	Limit int         `json:"limit"`
}

// PreferenceService 个人工作偏好与显式记忆服务。
type PreferenceService struct {
	db *gorm.DB
}

// NewPreferenceService 创建偏好服务。
func NewPreferenceService(db *gorm.DB) *PreferenceService {
	return &PreferenceService{db: db}
}

func NormalizeCustomInstructions(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	if utf8.RuneCountInString(trimmed) > MaxCustomInstructionsLength {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "custom_instructions_invalid")
	}
	return trimmed, nil
}

func NormalizeMemoryContent(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || utf8.RuneCountInString(trimmed) > MaxUserMemoryContentLength {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "user_memory_content_invalid")
	}
	return trimmed, nil
}

// GetProfile 读取当前用户个人工作偏好（无记录时返回默认空指令与开启状态）。
func (s *PreferenceService) GetProfile(ctx context.Context, userID string) (*WorkProfileDTO, error) {
	var row preferenceentity.UserWorkProfile
	err := s.db.WithContext(ctx).First(&row, "user_id = ?", userID).Error
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return &WorkProfileDTO{
				CustomInstructions: "",
				MemoryEnabled:      true,
				UpdatedAt:          common.NowUTC(),
			}, nil
		}
		return nil, err
	}
	return &WorkProfileDTO{
		CustomInstructions: row.CustomInstructions,
		MemoryEnabled:      row.MemoryEnabled,
		UpdatedAt:          row.UpdatedAt,
	}, nil
}

// UpdateProfile 更新个人工作偏好。
func (s *PreferenceService) UpdateProfile(ctx context.Context, userID, customInstructions string, memoryEnabled bool) (*WorkProfileDTO, error) {
	clean, err := NormalizeCustomInstructions(customInstructions)
	if err != nil {
		return nil, err
	}
	now := common.NowUTC()
	row := preferenceentity.UserWorkProfile{
		UserID:             userID,
		CustomInstructions: clean,
		MemoryEnabled:      memoryEnabled,
		UpdatedAt:          now,
	}
	if err := s.db.WithContext(ctx).Clauses(clause.OnConflict{
		Columns:   []clause.Column{{Name: "user_id"}},
		DoUpdates: clause.AssignmentColumns([]string{"custom_instructions", "memory_enabled", "updated_at"}),
	}).Create(&row).Error; err != nil {
		return nil, err
	}
	return &WorkProfileDTO{
		CustomInstructions: row.CustomInstructions,
		MemoryEnabled:      row.MemoryEnabled,
		UpdatedAt:          row.UpdatedAt,
	}, nil
}

// ListMemories 按最近更新时间倒序返回当前用户显式记忆。
func (s *PreferenceService) ListMemories(ctx context.Context, userID string) (*MemoryListDTO, error) {
	var rows []preferenceentity.UserMemory
	if err := s.db.WithContext(ctx).
		Where("user_id = ?", userID).
		Order("updated_at DESC, id DESC").
		Find(&rows).Error; err != nil {
		return nil, err
	}
	items := make([]MemoryDTO, 0, len(rows))
	for _, r := range rows {
		items = append(items, MemoryDTO{
			ID:        r.ID,
			Content:   r.Content,
			Source:    r.Source,
			CreatedAt: r.CreatedAt,
			UpdatedAt: r.UpdatedAt,
		})
	}
	return &MemoryListDTO{Items: items, Total: len(items), Limit: MaxUserMemories}, nil
}

// CreateMemory 新增一条显式记忆（上限 50 条）。
func (s *PreferenceService) CreateMemory(ctx context.Context, userID, content, source string) (*MemoryDTO, error) {
	clean, err := NormalizeMemoryContent(content)
	if err != nil {
		return nil, err
	}
	if source == "" {
		source = "manual"
	}
	var out MemoryDTO
	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		// 锁定用户行以串行化同一用户的并发记忆写入与配额检查。
		var u orgentity.User
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Select("id").
			First(&u, "id = ? AND deleted_time IS NULL", userID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusUnauthorized, "user_not_found")
			}
			return err
		}
		var count int64
		if err := tx.Model(&preferenceentity.UserMemory{}).Where("user_id = ?", userID).Count(&count).Error; err != nil {
			return err
		}
		if count >= MaxUserMemories {
			return common.NewDomainError(http.StatusConflict, "user_memory_limit_reached")
		}
		now := common.NowUTC()
		row := preferenceentity.UserMemory{
			ID:        common.NewID("mem"),
			UserID:    userID,
			Content:   clean,
			Source:    source,
			CreatedAt: now,
			UpdatedAt: now,
		}
		if err := tx.Create(&row).Error; err != nil {
			return err
		}
		out = MemoryDTO{
			ID:        row.ID,
			Content:   row.Content,
			Source:    row.Source,
			CreatedAt: row.CreatedAt,
			UpdatedAt: row.UpdatedAt,
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// UpdateMemory 修改指定显式记忆正文。
func (s *PreferenceService) UpdateMemory(ctx context.Context, userID, memoryID, content string) (*MemoryDTO, error) {
	clean, err := NormalizeMemoryContent(content)
	if err != nil {
		return nil, err
	}
	now := common.NowUTC()
	res := s.db.WithContext(ctx).
		Model(&preferenceentity.UserMemory{}).
		Where("id = ? AND user_id = ?", memoryID, userID).
		Updates(map[string]any{
			"content":    clean,
			"updated_at": now,
		})
	if res.Error != nil {
		return nil, res.Error
	}
	if res.RowsAffected == 0 {
		return nil, common.NewDomainError(http.StatusNotFound, "user_memory_not_found")
	}
	var row preferenceentity.UserMemory
	if err := s.db.WithContext(ctx).First(&row, "id = ? AND user_id = ?", memoryID, userID).Error; err != nil {
		return nil, err
	}
	return &MemoryDTO{
		ID:        row.ID,
		Content:   row.Content,
		Source:    row.Source,
		CreatedAt: row.CreatedAt,
		UpdatedAt: row.UpdatedAt,
	}, nil
}

// DeleteMemory 删除指定显式记忆。
func (s *PreferenceService) DeleteMemory(ctx context.Context, userID, memoryID string) error {
	res := s.db.WithContext(ctx).Where("id = ? AND user_id = ?", memoryID, userID).Delete(&preferenceentity.UserMemory{})
	if res.Error != nil {
		return res.Error
	}
	if res.RowsAffected == 0 {
		return common.NewDomainError(http.StatusNotFound, "user_memory_not_found")
	}
	return nil
}
