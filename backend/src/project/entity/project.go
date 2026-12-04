package entity

import (
	"athena-golang/src/common"
	"time"
)

// Project 对应 projects 表。
type Project struct {
	ID              string         `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID         string         `gorm:"column:owner_id;type:varchar(128);not null"`
	Name            string         `gorm:"column:name;type:varchar(120);not null"`
	Description     *string        `gorm:"column:description;type:varchar(500)"`
	Instructions    *string        `gorm:"column:instructions;type:text"`
	DefaultSkillIDs common.JSONRaw `gorm:"column:default_skill_ids;type:jsonb;not null;default:'[]'"`
	CreatedAt       time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt       time.Time      `gorm:"column:updated_at;type:timestamptz;not null"`
	DeletedTime     *time.Time     `gorm:"column:deleted_time;type:timestamptz"`
}

func (Project) TableName() string { return "projects" }
