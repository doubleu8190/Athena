package repository

import (
	"errors"
	"time"

	"athena-golang/src/file/entity"

	"gorm.io/gorm"
)

type SessionFileRepository struct{ db *gorm.DB }

func NewSessionFileRepository(db *gorm.DB) *SessionFileRepository          { return &SessionFileRepository{db: db} }
func (m *SessionFileRepository) WithDB(tx *gorm.DB) *SessionFileRepository { return &SessionFileRepository{db: tx} }
func (m *SessionFileRepository) Insert(e *entity.SessionFileEntity) error {
	return m.db.Create(e).Error
}
func (m *SessionFileRepository) UpdateByID(e *entity.SessionFileEntity) error {
	return m.db.Save(e).Error
}

func (m *SessionFileRepository) FindUploadRequest(sessionID, ownerID, idempotencyKey string) (*entity.SessionFileEntity, error) {
	var row entity.SessionFileEntity
	err := m.db.Where("session_id = ? AND owner_id = ? AND source = 'upload' AND idempotency_key = ?", sessionID, ownerID, idempotencyKey).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionFileRepository) FindByArtifactOrigin(sourceCallID string, outputIndex int) (*entity.SessionFileEntity, error) {
	var row entity.SessionFileEntity
	err := m.db.Where("source = 'artifact' AND source_call_id = ? AND output_index = ?", sourceCallID, outputIndex).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionFileRepository) CountBySessionID(sessionID string) (int64, error) {
	var count int64
	err := m.db.Model(&entity.SessionFileEntity{}).Where("session_id = ?", sessionID).Count(&count).Error
	return count, err
}

func (m *SessionFileRepository) GetByIDAndSessionAndOwner(fileID, sessionID, ownerID string) (*entity.SessionFileEntity, error) {
	var row entity.SessionFileEntity
	err := m.db.Where("id = ? AND session_id = ? AND owner_id = ?", fileID, sessionID, ownerID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionFileRepository) GetVisible(sessionID, ownerID, fileID string) (*entity.SessionFileEntity, error) {
	var row entity.SessionFileEntity
	err := m.db.Raw(
		`SELECT sf.* FROM session_files sf
		 INNER JOIN sessions s ON s.id = sf.session_id
		 WHERE sf.id = ? AND sf.session_id = ? AND sf.owner_id = ?
		   AND s.owner_id = ? AND s.deleted_time IS NULL`,
		fileID, sessionID, ownerID, ownerID,
	).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *SessionFileRepository) ListVisible(sessionID, ownerID string, afterCreatedAt *time.Time, afterID string, limitPlusOne int) ([]entity.SessionFileEntity, error) {
	var rows []entity.SessionFileEntity
	sql := `SELECT sf.* FROM session_files sf
		INNER JOIN sessions s ON s.id = sf.session_id
		WHERE sf.session_id = ? AND sf.owner_id = ? AND s.owner_id = ? AND s.deleted_time IS NULL`
	args := []any{sessionID, ownerID, ownerID}
	if afterCreatedAt != nil && afterID != "" {
		sql += " AND (sf.created_at > ? OR (sf.created_at = ? AND sf.id > ?))"
		args = append(args, *afterCreatedAt, *afterCreatedAt, afterID)
	}
	sql += " ORDER BY sf.created_at ASC, sf.id ASC LIMIT ?"
	args = append(args, limitPlusOne)
	err := m.db.Raw(sql, args...).Scan(&rows).Error
	return rows, err
}

func (m *SessionFileRepository) ListBySessionID(sessionID string) ([]entity.SessionFileEntity, error) {
	var rows []entity.SessionFileEntity
	err := m.db.Where("session_id = ?", sessionID).Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

// FindReferencedObjectKeys 离线文件维护专用：批量查询仍被任意业务表引用的对象存储键，防止误删活跃对象。
func (m *SessionFileRepository) FindReferencedObjectKeys(keys []string) ([]string, error) {
	if len(keys) == 0 {
		return nil, nil
	}
	var refs []string
	sql := `SELECT object_key AS key FROM session_files WHERE object_key IN ?
		UNION
		SELECT extracted_text_key AS key FROM session_files WHERE extracted_text_key IN ?
		UNION
		SELECT object_key AS key FROM skill_versions WHERE object_key IN ?
		UNION
		SELECT log_object_key AS key FROM skill_executions WHERE log_object_key IN ?
		UNION
		SELECT storage_key AS key FROM knowledge_sources WHERE storage_key IN ?`
	err := m.db.Raw(sql, keys, keys, keys, keys, keys).Pluck("key", &refs).Error
	return refs, err
}
