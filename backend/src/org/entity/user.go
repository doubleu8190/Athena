package entity

import (
	"time"
)

// User 对应 users 表。
type User struct {
	ID              string     `gorm:"column:id;primaryKey;type:varchar(128)"`
	Email           *string    `gorm:"column:email;type:varchar(320)"`
	PasswordHash    *string    `gorm:"column:password_hash;type:varchar(255)"`
	DisplayName     *string    `gorm:"column:display_name;type:varchar(80)"`
	Status          string     `gorm:"column:status;type:varchar(16);not null"`
	Role            string     `gorm:"column:role;type:varchar(16);not null;default:'member'"`
	AuthProvider    string     `gorm:"column:auth_provider;type:varchar(16);not null;default:'local'"`
	ExternalUnionID *string    `gorm:"column:external_union_id;type:varchar(128)"`
	ExternalOpenID  *string    `gorm:"column:external_open_id;type:varchar(128)"`
	EmployeeNo      *string    `gorm:"column:employee_no;type:varchar(64)"`
	AvatarURL       *string    `gorm:"column:avatar_url;type:varchar(1024)"`
	JobTitle        *string    `gorm:"column:job_title;type:varchar(120)"`
	LastSyncedAt    *time.Time `gorm:"column:last_synced_at;type:timestamptz"`
	CreatedAt       time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	UpdatedAt       time.Time  `gorm:"column:updated_at;type:timestamptz;not null"`
	DeletedTime     *time.Time `gorm:"column:deleted_time;type:timestamptz"`
}

func (User) TableName() string { return "users" }
