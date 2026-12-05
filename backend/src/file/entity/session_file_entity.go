package entity

import "time"

type SessionFileEntity struct {
	ID                  string    `gorm:"column:id;primaryKey"`
	SessionID           string    `gorm:"column:session_id"`
	OwnerID             string    `gorm:"column:owner_id"`
	Source              string    `gorm:"column:source"`
	Filename            string    `gorm:"column:filename"`
	Label               *string   `gorm:"column:label"`
	MimeType            string    `gorm:"column:mime_type"`
	SizeBytes           int64     `gorm:"column:size_bytes"`
	SHA256              string    `gorm:"column:sha256"`
	ObjectKey           string    `gorm:"column:object_key"`
	SourceCallID        *string   `gorm:"column:source_call_id"`
	OutputIndex         *int      `gorm:"column:output_index"`
	IdempotencyKey      *string   `gorm:"column:idempotency_key"`
	RequestFingerprint  *string   `gorm:"column:request_fingerprint"`
	ExtractionStatus    string    `gorm:"column:extraction_status"`
	ExtractedTextKey    *string   `gorm:"column:extracted_text_key"`
	ExtractedTextBytes  *int64    `gorm:"column:extracted_text_bytes"`
	ExtractionErrorCode *string   `gorm:"column:extraction_error_code"`
	CreatedAt           time.Time `gorm:"column:created_at"`
}

func (SessionFileEntity) TableName() string { return "session_files" }
