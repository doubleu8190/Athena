package entity

import (
	"time"
)

// ResourceVisibilityGrant 对应 resource_visibility_grants 表。
type ResourceVisibilityGrant struct {
	ID                    string    `gorm:"column:id;primaryKey;type:varchar(64)"`
	ResourceType          string    `gorm:"column:resource_type;type:varchar(32);not null"`
	ResourceID            string    `gorm:"column:resource_id;type:varchar(128);not null"`
	TargetType            string    `gorm:"column:target_type;type:varchar(16);not null"`
	TargetID              string    `gorm:"column:target_id;type:varchar(64);not null"`
	IncludeSubdepartments bool      `gorm:"column:include_subdepartments;not null;default:true"`
	CreatedAt             time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (ResourceVisibilityGrant) TableName() string { return "resource_visibility_grants" }
