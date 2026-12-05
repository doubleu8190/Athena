package entity

import (
	"time"

	"athena-golang/src/config/typehandler"
)

type ProjectEntity struct {
	ID              string                 `gorm:"column:id;primaryKey"`
	OwnerID         string                 `gorm:"column:owner_id"`
	Name            string                 `gorm:"column:name"`
	Description     *string                `gorm:"column:description"`
	Instructions    *string                `gorm:"column:instructions"`
	DefaultSkillIDs typehandler.StringList `gorm:"column:default_skill_ids;type:jsonb"`
	CreatedAt       time.Time              `gorm:"column:created_at"`
	UpdatedAt       time.Time              `gorm:"column:updated_at"`
	DeletedTime     *time.Time             `gorm:"column:deleted_time"`
}

func (ProjectEntity) TableName() string { return "projects" }
