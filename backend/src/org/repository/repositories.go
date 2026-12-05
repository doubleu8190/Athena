package repository

import (
	"errors"

	"athena-golang/src/org/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type UserRepository struct{ db *gorm.DB }

func NewUserRepository(db *gorm.DB) *UserRepository             { return &UserRepository{db: db} }
func (m *UserRepository) WithDB(tx *gorm.DB) *UserRepository    { return &UserRepository{db: tx} }
func (m *UserRepository) DB() *gorm.DB                      { return m.db }
func (m *UserRepository) Insert(e *entity.UserEntity) error { return m.db.Create(e).Error }
func (m *UserRepository) UpdateByID(e *entity.UserEntity) error {
	return m.db.Save(e).Error
}

func (m *UserRepository) SelectByID(id string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) SelectActiveOrNotDeletedByID(id string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Where("id = ? AND deleted_time IS NULL", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) SelectActiveByID(id string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Where("id = ? AND status = ? AND deleted_time IS NULL", id, "active").First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) SelectByEmailNotDeleted(email string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Where("email = ? AND deleted_time IS NULL", email).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) SelectByEmailNotDeletedForUpdate(email string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("email = ? AND deleted_time IS NULL", email).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) SelectByIDForUpdate(userID string) (*entity.UserEntity, error) {
	var row entity.UserEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND deleted_time IS NULL", userID).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *UserRepository) CountActiveSuperAdminsForUpdate() (int64, error) {
	var count int64
	err := m.db.Raw(
		"SELECT COUNT(*) FROM (SELECT id FROM users WHERE role = 'super_admin' AND status = 'active' AND deleted_time IS NULL FOR UPDATE) t",
	).Scan(&count).Error
	return count, err
}

func (m *UserRepository) ListAllNotDeleted() ([]entity.UserEntity, error) {
	var rows []entity.UserEntity
	err := m.db.Where("deleted_time IS NULL").Find(&rows).Error
	return rows, err
}

func (m *UserRepository) ListActiveNotDeleted() ([]entity.UserEntity, error) {
	var rows []entity.UserEntity
	err := m.db.Where("status = ? AND deleted_time IS NULL", "active").Find(&rows).Error
	return rows, err
}

func (m *UserRepository) ListActiveMockUsers() ([]entity.UserEntity, error) {
	var rows []entity.UserEntity
	err := m.db.Where("auth_provider = ? AND status = ? AND deleted_time IS NULL", "mock", "active").
		Order("employee_no ASC, id ASC").
		Find(&rows).Error
	return rows, err
}

type DepartmentRepository struct{ db *gorm.DB }

func NewDepartmentRepository(db *gorm.DB) *DepartmentRepository          { return &DepartmentRepository{db: db} }
func (m *DepartmentRepository) WithDB(tx *gorm.DB) *DepartmentRepository { return &DepartmentRepository{db: tx} }
func (m *DepartmentRepository) DB() *gorm.DB                         { return m.db }
func (m *DepartmentRepository) Insert(e *entity.DepartmentEntity) error {
	return m.db.Create(e).Error
}
func (m *DepartmentRepository) UpdateByID(e *entity.DepartmentEntity) error {
	return m.db.Save(e).Error
}

func (m *DepartmentRepository) SelectByID(id string) (*entity.DepartmentEntity, error) {
	var row entity.DepartmentEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *DepartmentRepository) ListAll() ([]entity.DepartmentEntity, error) {
	var rows []entity.DepartmentEntity
	err := m.db.Order("path ASC, order_index ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *DepartmentRepository) ListAllActive() ([]entity.DepartmentEntity, error) {
	var rows []entity.DepartmentEntity
	err := m.db.Where("status = ?", "active").Order("path ASC, order_index ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *DepartmentRepository) ListActiveByIDs(ids []string) ([]entity.DepartmentEntity, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	var rows []entity.DepartmentEntity
	err := m.db.Where("id IN ? AND status = ?", ids, "active").Find(&rows).Error
	return rows, err
}

type UserDepartmentRepository struct{ db *gorm.DB }

func NewUserDepartmentRepository(db *gorm.DB) *UserDepartmentRepository {
	return &UserDepartmentRepository{db: db}
}
func (m *UserDepartmentRepository) WithDB(tx *gorm.DB) *UserDepartmentRepository {
	return &UserDepartmentRepository{db: tx}
}
func (m *UserDepartmentRepository) Insert(e *entity.UserDepartmentEntity) error {
	return m.db.Create(e).Error
}
func (m *UserDepartmentRepository) DeleteByUserID(userID string) error {
	return m.db.Where("user_id = ?", userID).Delete(&entity.UserDepartmentEntity{}).Error
}
func (m *UserDepartmentRepository) ListAll() ([]entity.UserDepartmentEntity, error) {
	var rows []entity.UserDepartmentEntity
	err := m.db.Find(&rows).Error
	return rows, err
}
func (m *UserDepartmentRepository) ListByUserID(userID string) ([]entity.UserDepartmentEntity, error) {
	var rows []entity.UserDepartmentEntity
	err := m.db.Where("user_id = ?", userID).Find(&rows).Error
	return rows, err
}
func (m *UserDepartmentRepository) ListByUserIDs(userIDs []string) ([]entity.UserDepartmentEntity, error) {
	if len(userIDs) == 0 {
		return nil, nil
	}
	var rows []entity.UserDepartmentEntity
	err := m.db.Where("user_id IN ?", userIDs).Order("is_primary DESC").Find(&rows).Error
	return rows, err
}
func (m *UserDepartmentRepository) ListByDepartmentIDs(deptIDs []string) ([]entity.UserDepartmentEntity, error) {
	if len(deptIDs) == 0 {
		return nil, nil
	}
	var rows []entity.UserDepartmentEntity
	err := m.db.Where("department_id IN ?", deptIDs).Find(&rows).Error
	return rows, err
}

type DeptAdminScopeRepository struct{ db *gorm.DB }

func NewDeptAdminScopeRepository(db *gorm.DB) *DeptAdminScopeRepository {
	return &DeptAdminScopeRepository{db: db}
}
func (m *DeptAdminScopeRepository) WithDB(tx *gorm.DB) *DeptAdminScopeRepository {
	return &DeptAdminScopeRepository{db: tx}
}
func (m *DeptAdminScopeRepository) Insert(e *entity.DeptAdminScopeEntity) error {
	return m.db.Create(e).Error
}
func (m *DeptAdminScopeRepository) DeleteByUserID(userID string) error {
	return m.db.Where("user_id = ?", userID).Delete(&entity.DeptAdminScopeEntity{}).Error
}
func (m *DeptAdminScopeRepository) ListByUserID(userID string) ([]entity.DeptAdminScopeEntity, error) {
	var rows []entity.DeptAdminScopeEntity
	err := m.db.Where("user_id = ?", userID).Find(&rows).Error
	return rows, err
}
func (m *DeptAdminScopeRepository) ListByUserIDs(userIDs []string) ([]entity.DeptAdminScopeEntity, error) {
	if len(userIDs) == 0 {
		return nil, nil
	}
	var rows []entity.DeptAdminScopeEntity
	err := m.db.Where("user_id IN ?", userIDs).Find(&rows).Error
	return rows, err
}
