package entity

import (
	"athena-golang/src/common"
	"time"
)

// SkillVersion 对应 skill_versions 表。
type SkillVersion struct {
	ID                     string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	SkillID                string         `gorm:"column:skill_id;type:varchar(128);not null"`
	Ordinal                int            `gorm:"column:ordinal;not null"`
	Label                  string         `gorm:"column:label;type:varchar(64);not null"`
	Guide                  string         `gorm:"column:guide;type:text;not null"`
	Manifest               common.JSONMap `gorm:"column:manifest;type:jsonb;not null"`
	ObjectKey              *string        `gorm:"column:object_key;type:varchar(1024)"`
	PackageSHA256          string         `gorm:"column:package_sha256;type:varchar(64);not null"`
	DependencyRequirements common.JSONRaw `gorm:"column:dependency_requirements;type:jsonb;not null"`
	DependencyCheck        common.JSONMap `gorm:"column:dependency_check;type:jsonb;not null"`
	CreatedBy              *string        `gorm:"column:created_by;type:varchar(128)"`
	RequestOperation       string         `gorm:"column:request_operation;type:varchar(16);not null"`
	IdempotencyKey         string         `gorm:"column:idempotency_key;type:varchar(128);not null"`
	RequestFingerprint     string         `gorm:"column:request_fingerprint;type:varchar(64);not null"`
	RequestTargetSkillID   *string        `gorm:"column:request_target_skill_id;type:varchar(128)"`
	CreatedAt              time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
}

func (SkillVersion) TableName() string { return "skill_versions" }
