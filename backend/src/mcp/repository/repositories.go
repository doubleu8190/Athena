package repository

import (
	"errors"

	"athena-golang/src/mcp/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type McpServerRepository struct{ db *gorm.DB }

func NewMcpServerRepository(db *gorm.DB) *McpServerRepository          { return &McpServerRepository{db: db} }
func (m *McpServerRepository) WithDB(tx *gorm.DB) *McpServerRepository { return &McpServerRepository{db: tx} }
func (m *McpServerRepository) Insert(e *entity.McpServerEntity) error {
	return m.db.Create(e).Error
}
func (m *McpServerRepository) UpdateByID(e *entity.McpServerEntity) error {
	return m.db.Save(e).Error
}

func (m *McpServerRepository) SelectByID(id string) (*entity.McpServerEntity, error) {
	var row entity.McpServerEntity
	err := m.db.Where("id = ? AND deleted_at IS NULL", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *McpServerRepository) SelectByIDForUpdate(id string) (*entity.McpServerEntity, error) {
	var row entity.McpServerEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND deleted_at IS NULL", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *McpServerRepository) ListActive(enabled *bool) ([]entity.McpServerEntity, error) {
	q := m.db.Where("deleted_at IS NULL")
	if enabled != nil {
		q = q.Where("enabled = ?", *enabled)
	}
	var rows []entity.McpServerEntity
	err := q.Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

type McpToolRepository struct{ db *gorm.DB }

func NewMcpToolRepository(db *gorm.DB) *McpToolRepository          { return &McpToolRepository{db: db} }
func (m *McpToolRepository) WithDB(tx *gorm.DB) *McpToolRepository { return &McpToolRepository{db: tx} }
func (m *McpToolRepository) Insert(e *entity.McpToolEntity) error {
	return m.db.Create(e).Error
}
func (m *McpToolRepository) UpdateByID(e *entity.McpToolEntity) error {
	return m.db.Save(e).Error
}
func (m *McpToolRepository) UpdateDiscoveredFields(tool *entity.McpToolEntity) error {
	return m.db.Model(tool).Select("description", "input_schema_json").Updates(tool).Error
}

func (m *McpToolRepository) DeleteByIDs(ids []string) error {
	if len(ids) == 0 {
		return nil
	}
	return m.db.Where("id IN ?", ids).Delete(&entity.McpToolEntity{}).Error
}
func (m *McpToolRepository) DeleteByServerID(serverID string) error {
	return m.db.Where("server_id = ?", serverID).Delete(&entity.McpToolEntity{}).Error
}

func (m *McpToolRepository) SelectByID(id string) (*entity.McpToolEntity, error) {
	var row entity.McpToolEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *McpToolRepository) ListByServerID(serverID string) ([]entity.McpToolEntity, error) {
	var rows []entity.McpToolEntity
	err := m.db.Where("server_id = ?", serverID).Order("model_name ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *McpToolRepository) ListByServerIDs(serverIDs []string) ([]entity.McpToolEntity, error) {
	if len(serverIDs) == 0 {
		return nil, nil
	}
	var rows []entity.McpToolEntity
	err := m.db.Where("server_id IN ?", serverIDs).Order("model_name ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *McpToolRepository) ListByIDs(ids []string) ([]entity.McpToolEntity, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	var rows []entity.McpToolEntity
	err := m.db.Where("id IN ?", ids).Find(&rows).Error
	return rows, err
}
