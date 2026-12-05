package entity

import "time"

// AuthSessionEntity 服务端可撤销登录会话实体（映射 auth_sessions 表）。
type AuthSessionEntity struct {
	ID          string     `gorm:"column:id;primaryKey"`
	UserID      string     `gorm:"column:user_id"`
	TokenHash   string     `gorm:"column:token_hash"`
	ExpiresAt   time.Time  `gorm:"column:expires_at"`
	RevokedTime *time.Time `gorm:"column:revoked_time"`
	CreatedAt   time.Time  `gorm:"column:created_at"`
}

func (AuthSessionEntity) TableName() string {
	return "auth_sessions"
}
