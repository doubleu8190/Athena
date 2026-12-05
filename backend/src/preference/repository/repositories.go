package repository

import (
	"errors"

	"athena-golang/src/preference/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type UserWorkProfileRepository struct{ db *gorm.DB }

func NewUserWorkProfileRepository(db *gorm.DB) *UserWorkProfileRepository {
	return &UserWorkProfileRepository{db: db}
}
func (m *UserWorkProfileRepository) WithDB(tx *gorm.DB) *UserWorkProfileRepository {
	return &UserWorkProfileRepository{db: tx}
}

func (m *UserWorkProfileRepository) SelectByUserID(userID string) (*entity.UserWorkProfileEntity, error) {
	var row entity.UserWorkProfileEntity
	err := m.db.Where("user_id = ?", userID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserWorkProfileRepository) Insert(e *entity.UserWorkProfileEntity) error {
	return m.db.Create(e).Error
}

func (m *UserWorkProfileRepository) UpdateByID(e *entity.UserWorkProfileEntity) error {
	return m.db.Save(e).Error
}

type UserMemoryRepository struct{ db *gorm.DB }

func NewUserMemoryRepository(db *gorm.DB) *UserMemoryRepository {
	return &UserMemoryRepository{db: db}
}
func (m *UserMemoryRepository) WithDB(tx *gorm.DB) *UserMemoryRepository {
	return &UserMemoryRepository{db: tx}
}
func (m *UserMemoryRepository) Insert(e *entity.UserMemoryEntity) error { return m.db.Create(e).Error }
func (m *UserMemoryRepository) UpdateByID(e *entity.UserMemoryEntity) error {
	return m.db.Save(e).Error
}
func (m *UserMemoryRepository) DeleteByID(id string) error {
	return m.db.Where("id = ?", id).Delete(&entity.UserMemoryEntity{}).Error
}

func (m *UserMemoryRepository) ListByUserID(userID string) ([]entity.UserMemoryEntity, error) {
	var rows []entity.UserMemoryEntity
	err := m.db.Where("user_id = ?", userID).Order("updated_at DESC, id DESC").Find(&rows).Error
	return rows, err
}

func (m *UserMemoryRepository) CountByUserID(userID string) (int64, error) {
	var count int64
	err := m.db.Model(&entity.UserMemoryEntity{}).Where("user_id = ?", userID).Count(&count).Error
	return count, err
}

func (m *UserMemoryRepository) SelectByIDAndUserForUpdate(memoryID, userID string) (*entity.UserMemoryEntity, error) {
	var row entity.UserMemoryEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND user_id = ?", memoryID, userID).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
