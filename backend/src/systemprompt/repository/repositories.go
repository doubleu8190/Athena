package repository

import (
	"errors"

	"athena-golang/src/systemprompt/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type SystemPromptSettingRepository struct{ db *gorm.DB }

func NewSystemPromptSettingRepository(db *gorm.DB) *SystemPromptSettingRepository {
	return &SystemPromptSettingRepository{db: db}
}
func (m *SystemPromptSettingRepository) WithDB(tx *gorm.DB) *SystemPromptSettingRepository {
	return &SystemPromptSettingRepository{db: tx}
}

func (m *SystemPromptSettingRepository) SelectByKind(kind string) (*entity.SystemPromptSettingEntity, error) {
	var row entity.SystemPromptSettingEntity
	err := m.db.Where("kind = ?", kind).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SystemPromptSettingRepository) SelectByKindForUpdate(kind string) (*entity.SystemPromptSettingEntity, error) {
	var row entity.SystemPromptSettingEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("kind = ?", kind).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SystemPromptSettingRepository) UpdateCurrentVersionID(kind, versionID string) error {
	return m.db.Model(&entity.SystemPromptSettingEntity{}).
		Where("kind = ?", kind).
		Update("current_version_id", versionID).Error
}

type SystemPromptVersionRepository struct{ db *gorm.DB }

func NewSystemPromptVersionRepository(db *gorm.DB) *SystemPromptVersionRepository {
	return &SystemPromptVersionRepository{db: db}
}
func (m *SystemPromptVersionRepository) WithDB(tx *gorm.DB) *SystemPromptVersionRepository {
	return &SystemPromptVersionRepository{db: tx}
}
func (m *SystemPromptVersionRepository) Insert(e *entity.SystemPromptVersionEntity) error {
	return m.db.Create(e).Error
}

func (m *SystemPromptVersionRepository) SelectByIDAndKind(id, kind string) (*entity.SystemPromptVersionEntity, error) {
	var row entity.SystemPromptVersionEntity
	err := m.db.Where("id = ? AND kind = ?", id, kind).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SystemPromptVersionRepository) ListByKindPaged(kind string, page, pageSize int) ([]entity.SystemPromptVersionEntity, int64, error) {
	var total int64
	q := m.db.Model(&entity.SystemPromptVersionEntity{}).Where("kind = ?", kind)
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []entity.SystemPromptVersionEntity
	offset := max(0, (page-1)*pageSize)
	err := q.Order("created_at DESC, id DESC").Limit(pageSize).Offset(offset).Find(&rows).Error
	return rows, total, err
}
