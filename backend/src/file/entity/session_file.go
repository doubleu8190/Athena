package entity

import (
	"time"
)

// SessionFile 对应 session_files 表。
type SessionFile struct {
	ID                  string    `gorm:"column:id;primaryKey;type:varchar(128)"`
	SessionID           string    `gorm:"column:session_id;type:varchar(64);not null"`
	OwnerID             string    `gorm:"column:owner_id;type:varchar(128);not null"`
	Source              string    `gorm:"column:source;type:varchar(16);not null"`
	Filename            string    `gorm:"column:filename;type:varchar(255);not null"`
	Label               *string   `gorm:"column:label;type:varchar(255)"`
	MimeType            string    `gorm:"column:mime_type;type:varchar(255);not null"`
	SizeBytes           int64     `gorm:"column:size_bytes;not null"`
	SHA256              string    `gorm:"column:sha256;type:varchar(64);not null"`
	ObjectKey           string    `gorm:"column:object_key;type:varchar(1024);not null"`
	SourceCallID        *string   `gorm:"column:source_call_id;type:varchar(128)"`
	OutputIndex         *int      `gorm:"column:output_index"`
	IdempotencyKey      *string   `gorm:"column:idempotency_key;type:varchar(128)"`
	RequestFingerprint  *string   `gorm:"column:request_fingerprint;type:varchar(64)"`
	ExtractionStatus    string    `gorm:"column:extraction_status;type:varchar(16);not null;default:'none'"`
	ExtractedTextKey    *string   `gorm:"column:extracted_text_key;type:varchar(1024)"`
	ExtractedTextBytes  *int64    `gorm:"column:extracted_text_bytes"`
	ExtractionErrorCode *string   `gorm:"column:extraction_error_code;type:varchar(64)"`
	CreatedAt           time.Time `gorm:"column:created_at;type:timestamptz;not null"`
}

func (SessionFile) TableName() string { return "session_files" }
