package entity

import (
	"athena-golang/src/common"
	"time"
)

// RunRequest 对应 run_requests 表。
type RunRequest struct {
	ID          string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	OwnerID     string         `gorm:"column:owner_id;type:varchar(128);not null"`
	SessionID   string         `gorm:"column:session_id;type:varchar(64);not null"`
	Operation   string         `gorm:"column:operation;type:varchar(32);not null"`
	RequestID   string         `gorm:"column:request_id;type:varchar(128);not null"`
	Fingerprint string         `gorm:"column:fingerprint;type:varchar(64);not null"`
	Result      common.JSONMap `gorm:"column:result;type:jsonb;not null"`
	CreatedAt   time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
}

func (RunRequest) TableName() string { return "run_requests" }
