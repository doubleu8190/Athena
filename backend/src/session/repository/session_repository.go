package repository

import (
	"errors"
	"strings"
	"time"

	"athena-golang/src/session/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type SessionRepository struct{ db *gorm.DB }

func NewSessionRepository(db *gorm.DB) *SessionRepository          { return &SessionRepository{db: db} }
func (m *SessionRepository) WithDB(tx *gorm.DB) *SessionRepository { return &SessionRepository{db: tx} }
func (m *SessionRepository) Insert(e *entity.SessionEntity) error {
	return m.db.Create(e).Error
}

func (m *SessionRepository) SelectByID(id string) (*entity.SessionEntity, error) {
	var row entity.SessionEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionRepository) SelectActiveByIDAndOwner(id, ownerID string) (*entity.SessionEntity, error) {
	var row entity.SessionEntity
	err := m.db.Where("id = ? AND owner_id = ? AND deleted_time IS NULL", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionRepository) SelectByIDAndOwnerForUpdate(id, ownerID string) (*entity.SessionEntity, error) {
	var row entity.SessionEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND owner_id = ?", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionRepository) SelectActiveByIDAndOwnerForUpdate(id, ownerID string) (*entity.SessionEntity, error) {
	var row entity.SessionEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", id, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionRepository) SelectActiveSessionIDsByProjectForUpdate(ownerID, projectID string) ([]string, error) {
	var ids []string
	err := m.db.Raw(
		"SELECT id FROM sessions WHERE owner_id = ? AND project_id = ? AND deleted_time IS NULL FOR UPDATE",
		ownerID, projectID,
	).Scan(&ids).Error
	return ids, err
}

func (m *SessionRepository) HasActiveSessionForProject(ownerID, projectID string) (bool, error) {
	var count int64
	err := m.db.Model(&entity.SessionEntity{}).
		Where("owner_id = ? AND project_id = ? AND deleted_time IS NULL", ownerID, projectID).
		Count(&count).Error
	return count > 0, err
}

func (m *SessionRepository) DetachProjectSessions(ownerID, projectID string) error {
	return m.db.Model(&entity.SessionEntity{}).
		Where("owner_id = ? AND project_id = ? AND deleted_time IS NULL", ownerID, projectID).
		Update("project_id", nil).Error
}

func (m *SessionRepository) CountActiveRuns(sessionID string) (int64, error) {
	var count int64
	err := m.db.Raw(
		"SELECT COUNT(*) FROM runs WHERE session_id = ? AND status IN ('queued','running','waiting_for_approval','waiting_for_input','waiting_for_subagents','waiting_approval','waiting_input')",
		sessionID,
	).Scan(&count).Error
	return count, err
}

func (m *SessionRepository) CountActiveRunsBySessionIDs(sessionIDs []string) (int64, error) {
	if len(sessionIDs) == 0 {
		return 0, nil
	}
	var count int64
	err := m.db.Raw(
		"SELECT COUNT(*) FROM runs WHERE session_id IN ? AND status IN ('queued','running','waiting_for_approval','waiting_for_input','waiting_for_subagents','waiting_approval','waiting_input')",
		sessionIDs,
	).Scan(&count).Error
	return count, err
}

func (m *SessionRepository) ListActiveByOwnerPaged(ownerID, projectID string, unbound bool, query string, page, pageSize int) ([]entity.SessionEntity, int64, error) {
	q := m.db.Model(&entity.SessionEntity{}).Where("owner_id = ? AND deleted_time IS NULL", ownerID)
	if projectID != "" {
		q = q.Where("project_id = ?", projectID)
	}
	if unbound {
		q = q.Where("project_id IS NULL")
	}
	if query != "" {
		escaped := strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(query)
		q = q.Where("title IS NOT NULL AND title ILIKE ? ESCAPE '\\'", "%"+escaped+"%")
	}
	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []entity.SessionEntity
	offset := max(0, (page-1)*pageSize)
	err := q.Order("updated_at DESC, id DESC").Limit(pageSize).Offset(offset).Find(&rows).Error
	return rows, total, err
}

func (m *SessionRepository) UpdateFields(sessionID, ownerID string, updates map[string]any) error {
	return m.db.Model(&entity.SessionEntity{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, ownerID).
		Updates(updates).Error
}

func (m *SessionRepository) SetTitleIfEmpty(ownerID, sessionID, title string, now time.Time) (int64, error) {
	tx := m.db.Model(&entity.SessionEntity{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL AND title IS NULL", sessionID, ownerID).
		Updates(map[string]any{"title": title, "updated_at": now})
	return tx.RowsAffected, tx.Error
}

func (m *SessionRepository) IncrementSequence(sessionID string, delta int64, now time.Time) (int64, error) {
	var seq int64
	err := m.db.Raw(
		"UPDATE sessions SET last_message_sequence = last_message_sequence + ?, updated_at = GREATEST(updated_at, ?) WHERE id = ? RETURNING last_message_sequence",
		delta, now, sessionID,
	).Scan(&seq).Error
	return seq, err
}
