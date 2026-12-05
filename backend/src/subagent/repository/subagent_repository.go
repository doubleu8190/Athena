package repository

import (
	"errors"

	"athena-golang/src/subagent/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type SubagentRepository struct{ db *gorm.DB }

func NewSubagentRepository(db *gorm.DB) *SubagentRepository          { return &SubagentRepository{db: db} }
func (m *SubagentRepository) WithDB(tx *gorm.DB) *SubagentRepository { return &SubagentRepository{db: tx} }
func (m *SubagentRepository) Insert(e *entity.SubagentEntity) error {
	return m.db.Create(e).Error
}
func (m *SubagentRepository) UpdateByID(e *entity.SubagentEntity) error {
	return m.db.Save(e).Error
}

func (m *SubagentRepository) SelectByID(id string) (*entity.SubagentEntity, error) {
	var row entity.SubagentEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SubagentRepository) SelectByIDForUpdate(id string) (*entity.SubagentEntity, error) {
	var row entity.SubagentEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SubagentRepository) ListNotDeleted(enabled *bool) ([]entity.SubagentEntity, error) {
	q := m.db.Where("deleted_at IS NULL")
	if enabled != nil {
		q = q.Where("enabled = ?", *enabled)
	}
	var rows []entity.SubagentEntity
	err := q.Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *SubagentRepository) CountActiveBySlug(slug, excludeID string) (int64, error) {
	q := m.db.Model(&entity.SubagentEntity{}).Where("slug = ? AND deleted_at IS NULL", slug)
	if excludeID != "" {
		q = q.Where("id != ?", excludeID)
	}
	var count int64
	err := q.Count(&count).Error
	return count, err
}
