package run

import (
	runentity "athena-golang/src/run/entity"
	"context"
	"errors"
	"net/http"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const hasReasoningSQL = "EXISTS (SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = runs.id)"

type ReasoningRound struct {
	RoundNo int    `json:"round_no"`
	Text    string `json:"text"`
}

type ReasoningPage struct {
	Items          []ReasoningRound `json:"items"`
	NextAfterRound *int             `json:"next_after_round"`
}

func (s *RunService) ListReasoning(ctx context.Context, sessionID, ownerID, runID string, afterRound, limit int) (*ReasoningPage, error) {
	if afterRound < 0 || limit < 1 || limit > 20 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_reasoning_query_invalid")
	}
	db := s.db.WithContext(ctx)
	var owned runentity.Run
	err := db.Select("runs.id").
		Joins("JOIN sessions ON sessions.id = runs.session_id").
		Where("runs.id = ? AND runs.session_id = ? AND runs.owner_id = ? AND runs.depth = 0 AND sessions.owner_id = ? AND sessions.deleted_time IS NULL",
			runID, sessionID, ownerID, ownerID).First(&owned).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, common.NewDomainError(http.StatusNotFound, "run_not_found")
	}
	if err != nil {
		return nil, err
	}
	page := &ReasoningPage{Items: []ReasoningRound{}}
	err = db.Table("run_reasoning_rounds").Select("round_no, text").
		Where("run_id = ? AND round_no > ?", runID, afterRound).
		Order("round_no ASC").Limit(limit + 1).Scan(&page.Items).Error
	if err != nil {
		return nil, err
	}
	if len(page.Items) > limit {
		page.Items = page.Items[:limit]
		page.NextAfterRound = &page.Items[limit-1].RoundNo
	}
	return page, nil
}

func (s *RunService) SaveReasoningRound(ctx context.Context, runID, workerID string, epoch int64, round int, reasoning string) (*RunEventDTO, error) {
	var saved *RunEventDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var current runentity.Run
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&current, "id = ?", runID).Error; err != nil {
			return err
		}
		now := common.NowUTC()
		if current.Status != StatusRunning || current.Depth != 0 || current.WorkerID == nil ||
			*current.WorkerID != workerID || current.ExecutionEpoch != epoch || current.LeaseExpiresAt == nil ||
			!current.LeaseExpiresAt.After(now) || current.CancelRequestedAt != nil {
			return gorm.ErrRecordNotFound
		}
		insert := tx.Exec(`INSERT INTO run_reasoning_rounds (run_id, round_no, text, created_at)
			VALUES (?, ?, ?, ?) ON CONFLICT (run_id, round_no) DO NOTHING`, runID, round, reasoning, now)
		if insert.Error != nil || insert.RowsAffected == 0 {
			return insert.Error
		}
		sequence := current.EventSequence + 1
		if err := tx.Model(&current).Update("event_sequence", sequence).Error; err != nil {
			return err
		}
		event := runentity.RunEvent{
			ID: common.NewID("evt"), RunID: runID, SessionID: current.SessionID, Sequence: sequence,
			Type: "run_reasoning_round_saved", CreatedAt: now, Payload: common.JSONMap{"round_no": round},
		}
		if err := tx.Create(&event).Error; err != nil {
			return err
		}
		saved = &RunEventDTO{
			ID: event.ID, RunID: runID, Sequence: sequence,
			Type: event.Type, CreatedAt: now, Payload: event.Payload,
		}
		return nil
	})
	return saved, err
}
