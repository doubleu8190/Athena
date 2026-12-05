package repository

import (
	"athena-golang/src/access/entity"

	"gorm.io/gorm"
)

// ResourceVisibilityGrantRepository 封装 resource_visibility_grants 表数据访问。
type ResourceVisibilityGrantRepository struct {
	db *gorm.DB
}

func NewResourceVisibilityGrantRepository(db *gorm.DB) *ResourceVisibilityGrantRepository {
	return &ResourceVisibilityGrantRepository{db: db}
}

func (m *ResourceVisibilityGrantRepository) WithDB(tx *gorm.DB) *ResourceVisibilityGrantRepository {
	return &ResourceVisibilityGrantRepository{db: tx}
}

func (m *ResourceVisibilityGrantRepository) Insert(e *entity.ResourceVisibilityGrantEntity) error {
	return m.db.Create(e).Error
}

func (m *ResourceVisibilityGrantRepository) DeleteByResource(resourceType, resourceID string) error {
	return m.db.Where("resource_type = ? AND resource_id = ?", resourceType, resourceID).
		Delete(&entity.ResourceVisibilityGrantEntity{}).Error
}

func (m *ResourceVisibilityGrantRepository) ListByResource(resourceType, resourceID string) ([]entity.ResourceVisibilityGrantEntity, error) {
	var rows []entity.ResourceVisibilityGrantEntity
	err := m.db.Where("resource_type = ? AND resource_id = ?", resourceType, resourceID).
		Find(&rows).Error
	return rows, err
}

func (m *ResourceVisibilityGrantRepository) ListByResources(resourceType string, resourceIDs []string) ([]entity.ResourceVisibilityGrantEntity, error) {
	if len(resourceIDs) == 0 {
		return nil, nil
	}
	var rows []entity.ResourceVisibilityGrantEntity
	err := m.db.Where("resource_type = ? AND resource_id IN ?", resourceType, resourceIDs).
		Find(&rows).Error
	return rows, err
}
