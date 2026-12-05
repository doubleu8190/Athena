package entity

import (
	"time"

	"athena-golang/src/config/typehandler"
)

type SkillEntity struct {
	ID                     string     `gorm:"column:id;primaryKey"`
	Slug                   string     `gorm:"column:slug"`
	Scope                  string     `gorm:"column:scope"`
	OwnerID                *string    `gorm:"column:owner_id"`
	OwnerDepartmentID      *string    `gorm:"column:owner_department_id"`
	DeletedAt              *time.Time `gorm:"column:deleted_at"`
	CurrentVersionID       *string    `gorm:"column:current_version_id"`
	Enabled                bool       `gorm:"column:enabled"`
	ScriptRequiresApproval bool       `gorm:"column:script_requires_approval"`
	Format                 string     `gorm:"column:format"`
	Featured               bool       `gorm:"column:featured"`
	StarterPrompt          *string    `gorm:"column:starter_prompt"`
	Revision               int        `gorm:"column:revision"`
	CreatedBy              *string    `gorm:"column:created_by"`
	CreatedAt              time.Time  `gorm:"column:created_at"`
	UpdatedAt              time.Time  `gorm:"column:updated_at"`
}

func (SkillEntity) TableName() string { return "skills" }

type SkillVersionEntity struct {
	ID                     string                 `gorm:"column:id;primaryKey"`
	SkillID                string                 `gorm:"column:skill_id"`
	Ordinal                int                    `gorm:"column:ordinal"`
	Label                  *string                `gorm:"column:label"`
	Guide                  string                 `gorm:"column:guide"`
	Manifest               typehandler.JSONMap    `gorm:"column:manifest;type:jsonb"`
	ObjectKey              *string                `gorm:"column:object_key"`
	PackageSHA256          *string                `gorm:"column:package_sha256"`
	DependencyRequirements typehandler.StringList `gorm:"column:dependency_requirements;type:jsonb"`
	DependencyCheck        typehandler.JSONMap    `gorm:"column:dependency_check;type:jsonb"`
	CreatedBy              *string                `gorm:"column:created_by"`
	RequestOperation       *string                `gorm:"column:request_operation"`
	IdempotencyKey         *string                `gorm:"column:idempotency_key"`
	RequestFingerprint     *string                `gorm:"column:request_fingerprint"`
	RequestTargetSkillID   *string                `gorm:"column:request_target_skill_id"`
	CreatedAt              time.Time              `gorm:"column:created_at"`
}

func (SkillVersionEntity) TableName() string { return "skill_versions" }

type SkillExecutionEntity struct {
	ID               string                 `gorm:"column:id;primaryKey"`
	RunID            string                 `gorm:"column:run_id"`
	SessionID        string                 `gorm:"column:session_id"`
	ToolCallRecordID string                 `gorm:"column:tool_call_record_id"`
	SkillID          string                 `gorm:"column:skill_id"`
	SkillVersionID   string                 `gorm:"column:skill_version_id"`
	ScriptPath       string                 `gorm:"column:script_path"`
	InputFileIDs     typehandler.StringList `gorm:"column:input_file_ids;type:jsonb"`
	ParametersSHA256 string                 `gorm:"column:parameters_sha256"`
	PythonVersion    *string                `gorm:"column:python_version"`
	DependencyCheck  typehandler.JSONMap    `gorm:"column:dependency_check;type:jsonb"`
	Status           string                 `gorm:"column:status"`
	LogObjectKey     *string                `gorm:"column:log_object_key"`
	LogTruncated     bool                   `gorm:"column:log_truncated"`
	LogErrorCode     *string                `gorm:"column:log_error_code"`
	ErrorCode        *string                `gorm:"column:error_code"`
	CleanupErrorCode *string                `gorm:"column:cleanup_error_code"`
	ResultArtifacts  typehandler.JSONList   `gorm:"column:result_artifacts;type:jsonb"`
	CreatedAt        time.Time              `gorm:"column:created_at"`
	FinishedAt       *time.Time             `gorm:"column:finished_at"`
}

func (SkillExecutionEntity) TableName() string { return "skill_executions" }
