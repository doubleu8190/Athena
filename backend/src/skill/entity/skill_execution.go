package entity

import (
	"athena-golang/src/common"
	"time"
)

// SkillExecution 对应 skill_executions 表。
type SkillExecution struct {
	ID               string         `gorm:"column:id;primaryKey;type:varchar(128)"`
	RunID            string         `gorm:"column:run_id;type:varchar(128);not null"`
	SessionID        string         `gorm:"column:session_id;type:varchar(64);not null"`
	ToolCallRecordID string         `gorm:"column:tool_call_record_id;type:varchar(128);not null"`
	SkillID          string         `gorm:"column:skill_id;type:varchar(128);not null"`
	SkillVersionID   string         `gorm:"column:skill_version_id;type:varchar(128);not null"`
	ScriptPath       string         `gorm:"column:script_path;type:varchar(512);not null"`
	InputFileIDs     common.JSONRaw `gorm:"column:input_file_ids;type:jsonb;not null"`
	ParametersSHA256 string         `gorm:"column:parameters_sha256;type:varchar(64);not null"`
	PythonVersion    string         `gorm:"column:python_version;type:varchar(64);not null"`
	DependencyCheck  common.JSONMap `gorm:"column:dependency_check;type:jsonb;not null"`
	Status           string         `gorm:"column:status;type:varchar(16);not null"`
	LogObjectKey     *string        `gorm:"column:log_object_key;type:varchar(1024)"`
	LogTruncated     bool           `gorm:"column:log_truncated;not null;default:false"`
	LogErrorCode     *string        `gorm:"column:log_error_code;type:varchar(128)"`
	ErrorCode        *string        `gorm:"column:error_code;type:varchar(128)"`
	CleanupErrorCode *string        `gorm:"column:cleanup_error_code;type:varchar(128)"`
	ResultArtifacts  common.JSONRaw `gorm:"column:result_artifacts;type:jsonb;not null"`
	CreatedAt        time.Time      `gorm:"column:created_at;type:timestamptz;not null"`
	FinishedAt       *time.Time     `gorm:"column:finished_at;type:timestamptz"`
}

func (SkillExecution) TableName() string { return "skill_executions" }
