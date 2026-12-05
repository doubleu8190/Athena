package repository

import (
	"errors"
	"time"

	"athena-golang/src/auth/entity"

	"gorm.io/gorm"
)

// AuthSessionRepository 封装 auth_sessions 表数据访问。
type AuthSessionRepository struct {
	db *gorm.DB
}

func NewAuthSessionRepository(db *gorm.DB) *AuthSessionRepository {
	return &AuthSessionRepository{db: db}
}

func (m *AuthSessionRepository) WithDB(tx *gorm.DB) *AuthSessionRepository {
	return &AuthSessionRepository{db: tx}
}

func (m *AuthSessionRepository) Insert(e *entity.AuthSessionEntity) error {
	return m.db.Create(e).Error
}

func (m *AuthSessionRepository) SelectActiveByTokenHash(tokenHash string, now time.Time) (*entity.AuthSessionEntity, error) {
	var row entity.AuthSessionEntity
	err := m.db.Where("token_hash = ? AND revoked_time IS NULL AND expires_at > ?", tokenHash, now).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *AuthSessionRepository) SelectActiveByIDAndUser(sessionID, userID string, now time.Time) (*entity.AuthSessionEntity, error) {
	var row entity.AuthSessionEntity
	err := m.db.Where("id = ? AND user_id = ? AND revoked_time IS NULL AND expires_at > ?", sessionID, userID, now).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *AuthSessionRepository) ExtendExpiry(sessionID string, extended time.Time) error {
	return m.db.Model(&entity.AuthSessionEntity{}).
		Where("id = ? AND revoked_time IS NULL", sessionID).
		Update("expires_at", extended).Error
}

func (m *AuthSessionRepository) RevokeAllByUserID(userID string, now time.Time) (int64, error) {
	res := m.db.Model(&entity.AuthSessionEntity{}).
		Where("user_id = ? AND revoked_time IS NULL", userID).
		Update("revoked_time", now)
	return res.RowsAffected, res.Error
}

func (m *AuthSessionRepository) RevokeOtherSessions(userID, keepSessionID string, now time.Time) (int64, error) {
	res := m.db.Model(&entity.AuthSessionEntity{}).
		Where("user_id = ? AND id != ? AND revoked_time IS NULL", userID, keepSessionID).
		Update("revoked_time", now)
	return res.RowsAffected, res.Error
}

func (m *AuthSessionRepository) RevokeByTokenHash(tokenHash string, now time.Time) (int64, error) {
	res := m.db.Model(&entity.AuthSessionEntity{}).
		Where("token_hash = ? AND revoked_time IS NULL", tokenHash).
		Update("revoked_time", now)
	return res.RowsAffected, res.Error
}
