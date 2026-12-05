package repository

import (
	"errors"

	"athena-golang/src/llm/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type LlmModelProfileVersionRepository struct{ db *gorm.DB }

func NewLlmModelProfileVersionRepository(db *gorm.DB) *LlmModelProfileVersionRepository {
	return &LlmModelProfileVersionRepository{db: db}
}
func (m *LlmModelProfileVersionRepository) WithDB(tx *gorm.DB) *LlmModelProfileVersionRepository {
	return &LlmModelProfileVersionRepository{db: tx}
}
func (m *LlmModelProfileVersionRepository) Insert(e *entity.LlmModelProfileVersionEntity) error {
	return m.db.Create(e).Error
}
func (m *LlmModelProfileVersionRepository) UpdateByID(e *entity.LlmModelProfileVersionEntity) error {
	return m.db.Save(e).Error
}

func (m *LlmModelProfileVersionRepository) SelectByID(id string) (*entity.LlmModelProfileVersionEntity, error) {
	var row entity.LlmModelProfileVersionEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *LlmModelProfileVersionRepository) SelectActiveByIDForUpdate(id string) (*entity.LlmModelProfileVersionEntity, error) {
	var row entity.LlmModelProfileVersionEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND deleted_at IS NULL", id).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *LlmModelProfileVersionRepository) SelectEnabledByIDForShare(id string) (*entity.LlmModelProfileVersionEntity, error) {
	var row entity.LlmModelProfileVersionEntity
	err := m.db.Clauses(clause.Locking{Strength: "SHARE"}).
		Where("id = ? AND deleted_at IS NULL AND enabled = true", id).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *LlmModelProfileVersionRepository) ListNotDeleted() ([]entity.LlmModelProfileVersionEntity, error) {
	var rows []entity.LlmModelProfileVersionEntity
	err := m.db.Where("deleted_at IS NULL").Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *LlmModelProfileVersionRepository) ListUserVisibleEnabled() ([]entity.LlmModelProfileVersionEntity, error) {
	var rows []entity.LlmModelProfileVersionEntity
	err := m.db.Where("deleted_at IS NULL AND enabled = true AND visible_to_users = true").
		Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *LlmModelProfileVersionRepository) CountActiveSubagentsByModelProfileID(profileID string) (int64, error) {
	var count int64
	err := m.db.Raw(
		"SELECT COUNT(*) FROM subagents WHERE model_profile_id = ? AND deleted_at IS NULL",
		profileID,
	).Scan(&count).Error
	return count, err
}

type LlmDefaultModelProfileRepository struct{ db *gorm.DB }

func NewLlmDefaultModelProfileRepository(db *gorm.DB) *LlmDefaultModelProfileRepository {
	return &LlmDefaultModelProfileRepository{db: db}
}
func (m *LlmDefaultModelProfileRepository) WithDB(tx *gorm.DB) *LlmDefaultModelProfileRepository {
	return &LlmDefaultModelProfileRepository{db: tx}
}

func (m *LlmDefaultModelProfileRepository) SelectForUpdate() (*entity.LlmDefaultModelProfileEntity, error) {
	var row entity.LlmDefaultModelProfileEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("singleton_id = 1").First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *LlmDefaultModelProfileRepository) SelectActiveDefaultProfileID() (string, error) {
	var id string
	err := m.db.Raw(
		`SELECT d.profile_id FROM llm_default_model_profile d
		 JOIN llm_model_profile_versions p ON p.id = d.profile_id
		 WHERE d.singleton_id = 1 AND p.deleted_at IS NULL AND p.enabled = true`,
	).Scan(&id).Error
	return id, err
}

func (m *LlmDefaultModelProfileRepository) UpsertDefault(profileID string) error {
	return m.db.Exec(
		`INSERT INTO llm_default_model_profile (singleton_id, profile_id) VALUES (1, ?)
		 ON CONFLICT (singleton_id) DO UPDATE SET profile_id = EXCLUDED.profile_id`,
		profileID,
	).Error
}

type LlmCompressionPolicyVersionRepository struct{ db *gorm.DB }

func NewLlmCompressionPolicyVersionRepository(db *gorm.DB) *LlmCompressionPolicyVersionRepository {
	return &LlmCompressionPolicyVersionRepository{db: db}
}
func (m *LlmCompressionPolicyVersionRepository) WithDB(tx *gorm.DB) *LlmCompressionPolicyVersionRepository {
	return &LlmCompressionPolicyVersionRepository{db: tx}
}
func (m *LlmCompressionPolicyVersionRepository) Insert(e *entity.LlmCompressionPolicyVersionEntity) error {
	return m.db.Create(e).Error
}
func (m *LlmCompressionPolicyVersionRepository) SelectByID(id string) (*entity.LlmCompressionPolicyVersionEntity, error) {
	var row entity.LlmCompressionPolicyVersionEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type LlmCurrentCompressionPolicyRepository struct{ db *gorm.DB }

func NewLlmCurrentCompressionPolicyRepository(db *gorm.DB) *LlmCurrentCompressionPolicyRepository {
	return &LlmCurrentCompressionPolicyRepository{db: db}
}
func (m *LlmCurrentCompressionPolicyRepository) WithDB(tx *gorm.DB) *LlmCurrentCompressionPolicyRepository {
	return &LlmCurrentCompressionPolicyRepository{db: tx}
}

func (m *LlmCurrentCompressionPolicyRepository) SelectForUpdate() (*entity.LlmCurrentCompressionPolicyEntity, error) {
	var row entity.LlmCurrentCompressionPolicyEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("singleton_id = 1").First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *LlmCurrentCompressionPolicyRepository) SelectCurrentPolicyVersion() (*entity.LlmCompressionPolicyVersionEntity, error) {
	var row entity.LlmCompressionPolicyVersionEntity
	err := m.db.Raw(
		`SELECT v.* FROM llm_current_compression_policy c
		 JOIN llm_compression_policy_versions v ON v.id = c.policy_version_id
		 WHERE c.singleton_id = 1`,
	).Scan(&row).Error
	if err != nil {
		return nil, err
	}
	if row.ID == "" {
		return nil, nil
	}
	return &row, nil
}

func (m *LlmCurrentCompressionPolicyRepository) UpsertCurrent(policyVersionID string) error {
	return m.db.Exec(
		`INSERT INTO llm_current_compression_policy (singleton_id, policy_version_id) VALUES (1, ?)
		 ON CONFLICT (singleton_id) DO UPDATE SET policy_version_id = EXCLUDED.policy_version_id`,
		policyVersionID,
	).Error
}
