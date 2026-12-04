package entity

import (
	"time"
)

// Skill 对应 skills 表。
type Skill struct {
	ID                     string     `gorm:"column:id;primaryKey;type:varchar(128)"`
	Slug                   string     `gorm:"column:slug;type:varchar(64);not null"`
	Scope                  string     `gorm:"column:scope;type:varchar(16);not null;default:'company'"`
	OwnerID                *string    `gorm:"column:owner_id;type:varchar(128)"`
	OwnerDepartmentID      *string    `gorm:"column:owner_department_id;type:varchar(64)"`
	DeletedAt              *time.Time `gorm:"column:deleted_at;type:timestamptz"`
	CurrentVersionID       *string    `gorm:"column:current_version_id;type:varchar(128)"`
	Enabled                bool       `gorm:"column:enabled;not null;default:false"`
	ScriptRequiresApproval bool       `gorm:"column:script_requires_approval;not null;default:false"`
	Format                 string     `gorm:"column:format;type:varchar(16);not null;default:'package'"`
	Featured               bool       `gorm:"column:featured;not null;default:false"`
	StarterPrompt          *string    `gorm:"column:starter_prompt;type:varchar(500)"`
	Revision               int        `gorm:"column:revision;not null;default:1"`
	CreatedBy              *string    `gorm:"column:created_by;type:varchar(128)"`
	CreatedAt              time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt              time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (Skill) TableName() string { return "skills" }
