package entity

import "time"

// ResourceVisibilityGrantEntity 资源可见性授权实体（映射 resource_visibility_grants 表）。
type ResourceVisibilityGrantEntity struct {
	ID                    string    `gorm:"column:id;primaryKey"`
	ResourceType          string    `gorm:"column:resource_type"`
	ResourceID            string    `gorm:"column:resource_id"`
	TargetType            string    `gorm:"column:target_type"`
	TargetID              string    `gorm:"column:target_id"`
	IncludeSubdepartments bool      `gorm:"column:include_subdepartments"`
	CreatedAt             time.Time `gorm:"column:created_at"`
}

func (ResourceVisibilityGrantEntity) TableName() string {
	return "resource_visibility_grants"
}
