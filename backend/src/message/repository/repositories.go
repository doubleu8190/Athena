package repository

import (
	"errors"

	"athena-golang/src/message/entity"

	"gorm.io/gorm"
)

type ConversationMessageRepository struct{ db *gorm.DB }

func NewConversationMessageRepository(db *gorm.DB) *ConversationMessageRepository {
	return &ConversationMessageRepository{db: db}
}
func (m *ConversationMessageRepository) WithDB(tx *gorm.DB) *ConversationMessageRepository {
	return &ConversationMessageRepository{db: tx}
}
func (m *ConversationMessageRepository) Insert(e *entity.ConversationMessageEntity) error {
	return m.db.Create(e).Error
}
func (m *ConversationMessageRepository) UpdateByID(e *entity.ConversationMessageEntity) error {
	return m.db.Save(e).Error
}

func (m *ConversationMessageRepository) SelectByID(id string) (*entity.ConversationMessageEntity, error) {
	var row entity.ConversationMessageEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *ConversationMessageRepository) ListMainRunMessages(sessionID string, beforeSequence *int64, limitPlusOne int) ([]entity.ConversationMessageEntity, error) {
	var rows []entity.ConversationMessageEntity
	sql := `SELECT cm.*,
		(cm.role = 'assistant' AND r.status = 'completed' AND r.report_message_id = cm.id
		 AND EXISTS (SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = cm.run_id)) AS has_reasoning
		FROM conversation_messages cm
		INNER JOIN runs r ON r.id = cm.run_id
		WHERE cm.session_id = ? AND r.depth = 0`
	args := []any{sessionID}
	if beforeSequence != nil {
		sql += " AND cm.sequence < ?"
		args = append(args, *beforeSequence)
	}
	sql += " ORDER BY cm.sequence DESC LIMIT ?"
	args = append(args, limitPlusOne)
	err := m.db.Raw(sql, args...).Scan(&rows).Error
	return rows, err
}

func (m *ConversationMessageRepository) ListBySessionAfterSequence(sessionID string, afterSeq int64) ([]entity.ConversationMessageEntity, error) {
	var rows []entity.ConversationMessageEntity
	err := m.db.Where("session_id = ? AND sequence > ?", sessionID, afterSeq).
		Order("sequence ASC").Find(&rows).Error
	return rows, err
}

type ExecutionMessageRepository struct{ db *gorm.DB }

func NewExecutionMessageRepository(db *gorm.DB) *ExecutionMessageRepository {
	return &ExecutionMessageRepository{db: db}
}
func (m *ExecutionMessageRepository) WithDB(tx *gorm.DB) *ExecutionMessageRepository {
	return &ExecutionMessageRepository{db: tx}
}
func (m *ExecutionMessageRepository) Insert(e *entity.ExecutionMessageEntity) error {
	return m.db.Create(e).Error
}

func (m *ExecutionMessageRepository) AdvisoryLockSessionExecutionSequence(lockKey string) error {
	return m.db.Exec("SELECT pg_advisory_xact_lock(hashtext(?))", lockKey).Error
}

func (m *ExecutionMessageRepository) SelectMaxSequenceBySessionID(sessionID string) (int64, error) {
	var maxSeq int64
	err := m.db.Raw("SELECT COALESCE(MAX(sequence), 0) FROM execution_messages WHERE session_id = ?", sessionID).
		Scan(&maxSeq).Error
	return maxSeq, err
}

func (m *ExecutionMessageRepository) ListByRunID(runID string) ([]entity.ExecutionMessageEntity, error) {
	var rows []entity.ExecutionMessageEntity
	err := m.db.Where("run_id = ?", runID).Order("sequence ASC").Find(&rows).Error
	return rows, err
}
