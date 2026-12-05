package entity

import "time"

type UserMemoryEntity struct {
	ID        string    `gorm:"column:id;primaryKey"`
	UserID    string    `gorm:"column:user_id"`
	Content   string    `gorm:"column:content"`
	Source    string    `gorm:"column:source"`
	CreatedAt time.Time `gorm:"column:created_at"`
	UpdatedAt time.Time `gorm:"column:updated_at"`
}

func (UserMemoryEntity) TableName() string { return "user_memories" }

type UserWorkProfileEntity struct {
	UserID             string    `gorm:"column:user_id;primaryKey"`
	CustomInstructions string    `gorm:"column:custom_instructions"`
	MemoryEnabled      bool      `gorm:"column:memory_enabled"`
	UpdatedAt          time.Time `gorm:"column:updated_at"`
}

func (UserWorkProfileEntity) TableName() string { return "user_work_profiles" }
