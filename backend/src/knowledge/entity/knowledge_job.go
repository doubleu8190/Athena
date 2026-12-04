package entity

import (
	"time"
)

// KnowledgeJob 对应 knowledge_jobs 表。
type KnowledgeJob struct {
	ID            string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	OwnerID       string     `gorm:"column:owner_id;type:varchar(128);not null"`
	Kind          string     `gorm:"column:kind;type:varchar(16);not null"`
	TargetID      string     `gorm:"column:target_id;type:varchar(64);not null"`
	State         string     `gorm:"column:state;type:varchar(16);not null"`
	Attempt       int        `gorm:"column:attempt;not null"`
	LeaseUntil    *time.Time `gorm:"column:lease_until;type:timestamptz"`
	FencingToken  int        `gorm:"column:fencing_token;not null"`
	NextAttemptAt time.Time  `gorm:"column:next_attempt_at;type:timestamptz;not null"`
	ErrorCode     *string    `gorm:"column:error_code;type:varchar(64)"`
	CreatedAt     time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt     time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
}

func (KnowledgeJob) TableName() string { return "knowledge_jobs" }
