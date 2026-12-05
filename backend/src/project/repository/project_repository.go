package repository

import (
	"errors"
	"time"

	"athena-golang/src/project/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type ProjectRepository struct{ db *gorm.DB }

func NewProjectRepository(db *gorm.DB) *ProjectRepository          { return &ProjectRepository{db: db} }
func (m *ProjectRepository) WithDB(tx *gorm.DB) *ProjectRepository { return &ProjectRepository{db: tx} }
func (m *ProjectRepository) Insert(e *entity.ProjectEntity) error {
	return m.db.Create(e).Error
}

func (m *ProjectRepository) SelectActiveByIDAndOwner(id, ownerID string) (*entity.ProjectEntity, error) {
	var row entity.ProjectEntity
	err := m.db.Where("id = ? AND owner_id = ? AND deleted_time IS NULL", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *ProjectRepository) SelectByIDAndOwnerForUpdate(id, ownerID string) (*entity.ProjectEntity, error) {
	var row entity.ProjectEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND owner_id = ?", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *ProjectRepository) SelectActiveByIDAndOwnerForShare(id, ownerID string) (*entity.ProjectEntity, error) {
	var row entity.ProjectEntity
	err := m.db.Clauses(clause.Locking{Strength: "SHARE"}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *ProjectRepository) ListActiveByOwnerPaged(ownerID string, page, pageSize int) ([]entity.ProjectEntity, int64, error) {
	q := m.db.Model(&entity.ProjectEntity{}).Where("owner_id = ? AND deleted_time IS NULL", ownerID)
	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []entity.ProjectEntity
	offset := max(0, (page-1)*pageSize)
	err := q.Order("updated_at DESC, id DESC").Limit(pageSize).Offset(offset).Find(&rows).Error
	return rows, total, err
}

func (m *ProjectRepository) UpdateProjectFields(e *entity.ProjectEntity) error {
	return m.db.Model(&entity.ProjectEntity{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", e.ID, e.OwnerID).
		Updates(map[string]any{
			"name":              e.Name,
			"description":       e.Description,
			"instructions":      e.Instructions,
			"default_skill_ids": e.DefaultSkillIDs,
			"updated_at":        e.UpdatedAt,
		}).Error
}

func (m *ProjectRepository) SoftDelete(projectID, ownerID string, now time.Time) error {
	return m.db.Model(&entity.ProjectEntity{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, ownerID).
		Updates(map[string]any{
			"deleted_time": now,
			"updated_at":   now,
		}).Error
}

func (m *ProjectRepository) DeleteProjectKnowledgeBindings(projectID, ownerID string) error {
	return m.db.Exec(
		"DELETE FROM project_knowledge_bases WHERE project_id = ? AND owner_id = ?",
		projectID, ownerID,
	).Error
}
