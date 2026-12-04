package entity

import (
	"time"
)

// AuthSession 对应 auth_sessions 表。
type AuthSession struct {
	ID          string     `gorm:"column:id;primaryKey;type:varchar(64)"`
	UserID      string     `gorm:"column:user_id;type:varchar(128);not null"`
	TokenHash   string     `gorm:"column:token_hash;type:varchar(64);not null"`
	ExpiresAt   time.Time  `gorm:"column:expires_at;type:timestamptz;not null"`
	RevokedTime *time.Time `gorm:"column:revoked_time;type:timestamptz"`
	CreatedAt   time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
}

func (AuthSession) TableName() string { return "auth_sessions" }
