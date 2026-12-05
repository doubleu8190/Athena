package repository

import (
	"errors"
	"time"

	"athena-golang/src/run/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type RunRepository struct{ db *gorm.DB }

func NewRunRepository(db *gorm.DB) *RunRepository          { return &RunRepository{db: db} }
func (m *RunRepository) WithDB(tx *gorm.DB) *RunRepository { return &RunRepository{db: tx} }
func (m *RunRepository) Insert(e *entity.RunEntity) error {
	return m.db.Create(e).Error
}
func (m *RunRepository) UpdateByID(e *entity.RunEntity) error {
	return m.db.Save(e).Error
}

func (m *RunRepository) SelectByID(id string) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunRepository) SelectByIDAndSessionAndOwner(runID, sessionID, ownerID string) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Raw(
		`SELECT r.*, EXISTS(SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = r.id) AS has_reasoning
		 FROM runs r WHERE r.id = ? AND r.session_id = ? AND r.owner_id = ?`,
		runID, sessionID, ownerID,
	).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunRepository) SelectByIDForUpdate(id string) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunRepository) SelectByIDAndSessionAndOwnerForUpdate(runID, sessionID, ownerID string) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("id = ? AND session_id = ? AND owner_id = ?", runID, sessionID, ownerID).
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunRepository) SelectLatestMainRun(sessionID, ownerID string) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Where("session_id = ? AND owner_id = ? AND depth = 0", sessionID, ownerID).
		Order("created_at DESC, id DESC").
		First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunRepository) ListBySession(sessionID, ownerID string, limitPlusOne int) ([]entity.RunEntity, error) {
	var rows []entity.RunEntity
	err := m.db.Raw(
		`SELECT r.*, EXISTS(SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = r.id) AS has_reasoning
		 FROM runs r
		 WHERE r.session_id = ? AND r.owner_id = ? AND r.depth = 0
		 ORDER BY r.created_at DESC, r.id DESC
		 LIMIT ?`,
		sessionID, ownerID, limitPlusOne,
	).Scan(&rows).Error
	return rows, err
}

func (m *RunRepository) ClaimNextQueued(workerID string, leaseUntil, now time.Time) (*entity.RunEntity, error) {
	var row entity.RunEntity
	err := m.db.Transaction(func(tx *gorm.DB) error {
		err := tx.Raw(
			`SELECT * FROM runs
			 WHERE status = 'queued' OR (status = 'running' AND lease_expires_at < ?)
			 ORDER BY queued_at ASC NULLS LAST, created_at ASC
			 FOR UPDATE SKIP LOCKED
			 LIMIT 1`,
			now,
		).Scan(&row).Error
		if err != nil || row.ID == "" {
			return err
		}
		row.Status = "running"
		row.WorkerID = &workerID
		row.LeaseExpiresAt = &leaseUntil
		row.ExecutionEpoch++
		if row.FirstStartedAt == nil {
			row.FirstStartedAt = &now
		}
		row.ExecutionStartedAt = &now
		row.UpdatedAt = now
		return tx.Save(&row).Error
	})
	if err != nil || row.ID == "" {
		return nil, err
	}
	return &row, nil
}

func (m *RunRepository) IsCancelRequested(runID string) (bool, error) {
	var count int64
	err := m.db.Model(&entity.RunEntity{}).
		Where("id = ? AND (cancel_requested_at IS NOT NULL OR status = 'cancelled')", runID).
		Count(&count).Error
	return count > 0, err
}

func (m *RunRepository) RenewLease(runID, workerID string, leaseUntil, now time.Time) error {
	return m.db.Model(&entity.RunEntity{}).
		Where("id = ? AND worker_id = ? AND status = 'running'", runID, workerID).
		Updates(map[string]any{"lease_expires_at": leaseUntil, "updated_at": now}).Error
}

// ReclaimExpiredLeases 回收已过期的运行中 Run 租约并重新入队，防止 Worker 假死导致任务卡死。
func (m *RunRepository) ReclaimExpiredLeases(now time.Time) (int64, error) {
	res := m.db.Model(&entity.RunEntity{}).
		Where("status = 'running' AND lease_expires_at IS NOT NULL AND lease_expires_at < ?", now).
		Updates(map[string]any{
			"status":           "queued",
			"worker_id":        nil,
			"lease_expires_at": nil,
			"queued_at":        now,
			"updated_at":       now,
		})
	return res.RowsAffected, res.Error
}

// UpdateByIDWithEpoch 基于 execution_epoch 乐观并发保护更新 Run 状态，防止过期租约 Worker 脑裂写回。
func (m *RunRepository) UpdateByIDWithEpoch(e *entity.RunEntity) (bool, error) {
	res := m.db.Model(&entity.RunEntity{}).
		Where("id = ? AND execution_epoch = ?", e.ID, e.ExecutionEpoch).
		Updates(map[string]any{
			"status":            e.Status,
			"safe_error_code":   e.SafeErrorCode,
			"report_message_id": e.ReportMessageID,
			"usage":             e.Usage,
			"llm_request_count": e.LlmRequestCount,
			"finished_at":       e.FinishedAt,
			"updated_at":        e.UpdatedAt,
		})
	return res.RowsAffected > 0, res.Error
}

func (m *RunRepository) ListChildrenByParentRunID(parentRunID string) ([]entity.RunEntity, error) {
	var rows []entity.RunEntity
	err := m.db.Where("parent_run_id = ?", parentRunID).Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

func (m *RunRepository) ListChildrenByParentRunIDForUpdate(parentRunID string) ([]entity.RunEntity, error) {
	var rows []entity.RunEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).
		Where("parent_run_id = ?", parentRunID).
		Order("created_at ASC, id ASC").Find(&rows).Error
	return rows, err
}

type RunEventRepository struct{ db *gorm.DB }

func NewRunEventRepository(db *gorm.DB) *RunEventRepository          { return &RunEventRepository{db: db} }
func (m *RunEventRepository) WithDB(tx *gorm.DB) *RunEventRepository { return &RunEventRepository{db: tx} }
func (m *RunEventRepository) Insert(e *entity.RunEventEntity) error {
	return m.db.Create(e).Error
}
func (m *RunEventRepository) ListAfterSequence(runID string, afterSeq int64, limit int) ([]entity.RunEventEntity, error) {
	var rows []entity.RunEventEntity
	err := m.db.Where("run_id = ? AND sequence > ?", runID, afterSeq).
		Order("sequence ASC").Limit(limit).Find(&rows).Error
	return rows, err
}

type RunToolCallRepository struct{ db *gorm.DB }

func NewRunToolCallRepository(db *gorm.DB) *RunToolCallRepository          { return &RunToolCallRepository{db: db} }
func (m *RunToolCallRepository) WithDB(tx *gorm.DB) *RunToolCallRepository { return &RunToolCallRepository{db: tx} }
func (m *RunToolCallRepository) Insert(e *entity.RunToolCallEntity) error {
	return m.db.Create(e).Error
}
func (m *RunToolCallRepository) UpdateByID(e *entity.RunToolCallEntity) error {
	return m.db.Save(e).Error
}
func (m *RunToolCallRepository) ListByRunID(runID string) ([]entity.RunToolCallEntity, error) {
	var rows []entity.RunToolCallEntity
	err := m.db.Where("run_id = ?", runID).Order("ordinal ASC, id ASC").Find(&rows).Error
	return rows, err
}
func (m *RunToolCallRepository) SelectByIDAndRun(callID, runID string) (*entity.RunToolCallEntity, error) {
	var row entity.RunToolCallEntity
	err := m.db.Where("(id = ? OR tool_call_id = ?) AND run_id = ?", callID, callID, runID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunToolCallRepository) CountUnknownCalls(runID string) (int64, error) {
	var count int64
	err := m.db.Model(&entity.RunToolCallEntity{}).
		Where("run_id = ? AND status IN ('unknown','executing')", runID).
		Count(&count).Error
	return count, err
}

type RunInputRequestRepository struct{ db *gorm.DB }

func NewRunInputRequestRepository(db *gorm.DB) *RunInputRequestRepository {
	return &RunInputRequestRepository{db: db}
}
func (m *RunInputRequestRepository) WithDB(tx *gorm.DB) *RunInputRequestRepository {
	return &RunInputRequestRepository{db: tx}
}
func (m *RunInputRequestRepository) Insert(e *entity.RunInputRequestEntity) error {
	return m.db.Create(e).Error
}
func (m *RunInputRequestRepository) UpdateByID(e *entity.RunInputRequestEntity) error {
	return m.db.Save(e).Error
}
func (m *RunInputRequestRepository) SelectPendingByRunID(runID string) (*entity.RunInputRequestEntity, error) {
	var row entity.RunInputRequestEntity
	err := m.db.Where("run_id = ? AND status = 'pending'", runID).Order("created_at DESC").First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

func (m *RunInputRequestRepository) ListAnsweredByRunID(runID string) ([]entity.RunInputRequestEntity, error) {
	var rows []entity.RunInputRequestEntity
	err := m.db.Where("run_id = ? AND status = 'answered'", runID).Order("created_at ASC").Find(&rows).Error
	return rows, err
}

type RunRequestRepository struct{ db *gorm.DB }

func NewRunRequestRepository(db *gorm.DB) *RunRequestRepository          { return &RunRequestRepository{db: db} }
func (m *RunRequestRepository) WithDB(tx *gorm.DB) *RunRequestRepository { return &RunRequestRepository{db: tx} }
func (m *RunRequestRepository) Insert(e *entity.RunRequestEntity) error {
	return m.db.Create(e).Error
}
func (m *RunRequestRepository) FindByIdempotency(sessionID, ownerID, operation, requestID string) (*entity.RunRequestEntity, error) {
	var row entity.RunRequestEntity
	err := m.db.Where("session_id = ? AND owner_id = ? AND operation = ? AND request_id = ?", sessionID, ownerID, operation, requestID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type SessionContextSummaryRepository struct{ db *gorm.DB }

func NewSessionContextSummaryRepository(db *gorm.DB) *SessionContextSummaryRepository {
	return &SessionContextSummaryRepository{db: db}
}
func (m *SessionContextSummaryRepository) Insert(e *entity.SessionContextSummaryEntity) error {
	return m.db.Create(e).Error
}
func (m *SessionContextSummaryRepository) SelectLatestBySessionID(sessionID string) (*entity.SessionContextSummaryEntity, error) {
	var row entity.SessionContextSummaryEntity
	err := m.db.Where("session_id = ?", sessionID).Order("covered_through_sequence DESC, created_at DESC, id DESC").First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type RunReasoningRepository struct{ db *gorm.DB }

func NewRunReasoningRepository(db *gorm.DB) *RunReasoningRepository { return &RunReasoningRepository{db: db} }
func (m *RunReasoningRepository) UpsertRound(runID string, roundNo int64, text string, now time.Time) error {
	return m.db.Exec(
		`INSERT INTO run_reasoning_rounds (run_id, round_no, text, created_at)
		 VALUES (?, ?, ?, ?)
		 ON CONFLICT (run_id, round_no) DO UPDATE SET text = EXCLUDED.text`,
		runID, roundNo, text, now,
	).Error
}
func (m *RunReasoningRepository) ListByRunID(runID string) ([]entity.RunReasoningRoundEntity, error) {
	var rows []entity.RunReasoningRoundEntity
	err := m.db.Where("run_id = ?", runID).Order("round_no ASC").Find(&rows).Error
	return rows, err
}
func (m *RunReasoningRepository) ListAfterRound(runID string, afterRound int64) ([]entity.RunReasoningRoundEntity, error) {
	var rows []entity.RunReasoningRoundEntity
	err := m.db.Where("run_id = ? AND round_no > ?", runID, afterRound).Order("round_no ASC").Find(&rows).Error
	return rows, err
}
