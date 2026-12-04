package entity

import (
	"athena-golang/src/common"
	"time"
)

// RunEvent 对应 run_events 表。
type RunEvent struct {
	ID        string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	RunID     string         `gorm:"column:run_id;type:varchar(128);not null"`
	SessionID string         `gorm:"column:session_id;type:varchar(64);not null"`
	Sequence  int64          `gorm:"column:sequence;not null"`
	Type      string         `gorm:"column:type;type:varchar(64);not null"`
	CreatedAt time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	Payload   common.JSONMap `gorm:"column:payload;type:jsonb;not null"`
}

func (RunEvent) TableName() string { return "run_events" }
