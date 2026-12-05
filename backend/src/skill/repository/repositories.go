package repository

import (
	"errors"

	"athena-golang/src/skill/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type SkillRepository struct{ db *gorm.DB }

func NewSkillRepository(db *gorm.DB) *SkillRepository          { return &SkillRepository{db: db} }
func (m *SkillRepository) WithDB(tx *gorm.DB) *SkillRepository { return &SkillRepository{db: tx} }
func (m *SkillRepository) Insert(e *entity.SkillEntity) error {
	return m.db.Create(e).Error
}
func (m *SkillRepository) UpdateByID(e *entity.SkillEntity) error {
	return m.db.Save(e).Error
}

func (m *SkillRepository) SelectByID(id string) (*entity.SkillEntity, error) {
	var row entity.SkillEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SkillRepository) SelectByIDForUpdate(id string) (*entity.SkillEntity, error) {
	var row entity.SkillEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SkillRepository) ListNotDeleted() ([]entity.SkillEntity, error) {
	var rows []entity.SkillEntity
	err := m.db.Where("deleted_at IS NULL").Order("featured DESC, created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *SkillRepository) ListPersonalByOwner(ownerID string) ([]entity.SkillEntity, error) {
	var rows []entity.SkillEntity
	err := m.db.Where("scope = 'personal' AND owner_id = ? AND deleted_at IS NULL", ownerID).
		Order("updated_at DESC, id DESC").Find(&rows).Error
	return rows, err
}

func (m *SkillRepository) CountActiveBySlug(slug, scope, ownerID, excludeID string) (int64, error) {
	q := m.db.Model(&entity.SkillEntity{}).Where("slug = ? AND deleted_at IS NULL", slug)
	if scope == "personal" {
		q = q.Where("scope = 'personal' AND owner_id = ?", ownerID)
	} else {
		q = q.Where("scope != 'personal'")
	}
	if excludeID != "" {
		q = q.Where("id != ?", excludeID)
	}
	var count int64
	err := q.Count(&count).Error
	return count, err
}

type SkillVersionRepository struct{ db *gorm.DB }

func NewSkillVersionRepository(db *gorm.DB) *SkillVersionRepository { return &SkillVersionRepository{db: db} }
func (m *SkillVersionRepository) WithDB(tx *gorm.DB) *SkillVersionRepository {
	return &SkillVersionRepository{db: tx}
}
func (m *SkillVersionRepository) Insert(e *entity.SkillVersionEntity) error {
	return m.db.Create(e).Error
}

func (m *SkillVersionRepository) SelectByID(id string) (*entity.SkillVersionEntity, error) {
	var row entity.SkillVersionEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SkillVersionRepository) SelectByIDAndSkill(id, skillID string) (*entity.SkillVersionEntity, error) {
	var row entity.SkillVersionEntity
	err := m.db.Where("id = ? AND skill_id = ?", id, skillID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SkillVersionRepository) ListByIDs(ids []string) ([]entity.SkillVersionEntity, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	var rows []entity.SkillVersionEntity
	err := m.db.Where("id IN ?", ids).Find(&rows).Error
	return rows, err
}

func (m *SkillVersionRepository) ListBySkill(skillID string) ([]entity.SkillVersionEntity, error) {
	var rows []entity.SkillVersionEntity
	err := m.db.Where("skill_id = ?", skillID).Order("ordinal DESC, id DESC").Find(&rows).Error
	return rows, err
}

func (m *SkillVersionRepository) ListBySkillPaged(skillID string, page, pageSize int) ([]entity.SkillVersionEntity, int64, error) {
	q := m.db.Model(&entity.SkillVersionEntity{}).Where("skill_id = ?", skillID)
	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []entity.SkillVersionEntity
	offset := max(0, (page-1)*pageSize)
	err := q.Order("ordinal DESC, id DESC").Limit(pageSize).Offset(offset).Find(&rows).Error
	return rows, total, err
}

func (m *SkillVersionRepository) SelectMaxOrdinal(skillID string) (int, error) {
	var maxOrd int
	err := m.db.Raw("SELECT COALESCE(MAX(ordinal), 0) FROM skill_versions WHERE skill_id = ?", skillID).Scan(&maxOrd).Error
	return maxOrd, err
}

func (m *SkillVersionRepository) FindByIdempotency(op, key, actorID string) (*entity.SkillVersionEntity, error) {
	var row entity.SkillVersionEntity
	err := m.db.Where("request_operation = ? AND idempotency_key = ? AND created_by = ?", op, key, actorID).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type SkillExecutionRepository struct{ db *gorm.DB }

func NewSkillExecutionRepository(db *gorm.DB) *SkillExecutionRepository { return &SkillExecutionRepository{db: db} }
func (m *SkillExecutionRepository) WithDB(tx *gorm.DB) *SkillExecutionRepository {
	return &SkillExecutionRepository{db: tx}
}
func (m *SkillExecutionRepository) Insert(e *entity.SkillExecutionEntity) error {
	return m.db.Create(e).Error
}
func (m *SkillExecutionRepository) UpdateByID(e *entity.SkillExecutionEntity) error {
	return m.db.Save(e).Error
}

func (m *SkillExecutionRepository) SelectByToolCallRecordID(callID string) (*entity.SkillExecutionEntity, error) {
	var row entity.SkillExecutionEntity
	err := m.db.Where("tool_call_record_id = ?", callID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
