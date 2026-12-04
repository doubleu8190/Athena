package entity

import (
	"time"
)

// RunInputRequest 对应 run_input_requests 表。
type RunInputRequest struct {
	ID                string     `gorm:"column:id;primaryKey;type:varchar(128)"`
	RunID             string     `gorm:"column:run_id;type:varchar(128);not null"`
	SessionID         string     `gorm:"column:session_id;type:varchar(64);not null"`
	QuestionMessageID string     `gorm:"column:question_message_id;type:varchar(64);not null"`
	Status            string     `gorm:"column:status;type:varchar(32);not null"`
	AnswerMessageID   *string    `gorm:"column:answer_message_id;type:varchar(64)"`
	CreatedAt         time.Time  `gorm:"column:created_at;type:timestamptz;not null"`
	AnsweredAt        *time.Time `gorm:"column:answered_at;type:timestamptz"`
	ClosedAt          *time.Time `gorm:"column:closed_at;type:timestamptz"`
}

func (RunInputRequest) TableName() string { return "run_input_requests" }
