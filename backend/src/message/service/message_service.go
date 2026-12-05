package service

import (
	"slices"
	"strings"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	msgentity "athena-golang/src/message/entity"
	msgrepository "athena-golang/src/message/repository"
	msgmodel "athena-golang/src/message/model"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const (
	MaxPageSize        = 100
	MaxSessionIDLength = 64
	MaxViewerIDLength  = 128
)

type MessageService struct {
	conversationMessageRepository *msgrepository.ConversationMessageRepository
	sessionRepository             *sessrepository.SessionRepository
}

func NewMessageService(
	conversationMessageRepository *msgrepository.ConversationMessageRepository,
	sessionRepository *sessrepository.SessionRepository,
) *MessageService {
	return &MessageService{
		conversationMessageRepository: conversationMessageRepository,
		sessionRepository:             sessionRepository,
	}
}

func (s *MessageService) ListConversation(sessionID, viewerID string, beforeSequence *int64, limit int) (*msgmodel.ConversationMessageListResponse, error) {
	if strings.TrimSpace(sessionID) == "" || len(sessionID) > MaxSessionIDLength {
		return nil, web.ErrUnprocessable("invalid_session_id")
	}
	if strings.TrimSpace(viewerID) == "" || len(viewerID) > MaxViewerIDLength {
		return nil, web.ErrUnprocessable("invalid_viewer_id")
	}
	if limit < 1 || limit > MaxPageSize {
		return nil, web.ErrUnprocessable("invalid_pagination")
	}
	if beforeSequence != nil && *beforeSequence < 1 {
		return nil, web.ErrUnprocessable("invalid_before_sequence")
	}
	visible, err := s.sessionRepository.SelectActiveByIDAndOwner(sessionID, viewerID)
	if err != nil {
		return nil, err
	}
	if visible == nil {
		return nil, web.ErrNotFound("session_not_found")
	}
	fetched, err := s.conversationMessageRepository.ListMainRunMessages(sessionID, beforeSequence, limit+1)
	if err != nil {
		return nil, err
	}
	hasMore := len(fetched) > limit
	pageRows := fetched
	if hasMore {
		pageRows = fetched[:limit]
	}
	var nextBefore *int64
	if hasMore && len(pageRows) > 0 {
		seq := pageRows[len(pageRows)-1].Sequence
		nextBefore = &seq
	}
	slices.Reverse(pageRows)
	items := make([]msgmodel.ConversationMessageResponse, 0, len(pageRows))
	for i := range pageRows {
		items = append(items, msgmodel.ConversationMessageResponseFromEntity(&pageRows[i]))
	}
	return &msgmodel.ConversationMessageListResponse{
		Items:              items,
		NextBeforeSequence: nextBefore,
	}, nil
}

// ExecutionMessageWriter 原子化分配 execution_messages.sequence 并落库的共享组件。
type ExecutionMessageWriter struct {
	db                     *gorm.DB
	executionMessageRepository *msgrepository.ExecutionMessageRepository
}

func NewExecutionMessageWriter(db *gorm.DB, executionMessageRepository *msgrepository.ExecutionMessageRepository) *ExecutionMessageWriter {
	return &ExecutionMessageWriter{
		db:                     db,
		executionMessageRepository: executionMessageRepository,
	}
}

func (w *ExecutionMessageWriter) WriteParts(
	id, sessionID, runID, role string,
	parts []any,
	toolCallID, sourceMessageID *string,
	now *time.Time,
) (string, error) {
	msgID := id
	if msgID == "" {
		msgID = common.NewID("emsg")
	}
	ts := config.NowUTC()
	if now != nil {
		ts = *now
	}
	if parts == nil {
		parts = []any{}
	}
	e := &msgentity.ExecutionMessageEntity{
		ID:              msgID,
		SessionID:       sessionID,
		RunID:           runID,
		ThreadID:        runID,
		Role:            role,
		Parts:           typehandler.JSONList(parts),
		ToolCallID:      toolCallID,
		SourceMessageID: sourceMessageID,
		CreatedAt:       ts,
		Metadata:        typehandler.JSONMap{},
	}
	err := w.db.Transaction(func(tx *gorm.DB) error {
		em := w.executionMessageRepository.WithDB(tx)
		if e.SessionID != "" {
			if err := em.AdvisoryLockSessionExecutionSequence("exec_seq:" + e.SessionID); err != nil {
				return err
			}
			maxSeq, err := em.SelectMaxSequenceBySessionID(e.SessionID)
			if err != nil {
				return err
			}
			e.Sequence = maxSeq + 1
		} else if e.Sequence == 0 {
			e.Sequence = 1
		}
		return em.Insert(e)
	})
	return msgID, err
}

func (w *ExecutionMessageWriter) WriteText(sessionID, runID, role, text string, now *time.Time) (string, error) {
	return w.WriteParts("", sessionID, runID, role, []any{map[string]any{"type": "text", "text": text}}, nil, nil, now)
}

func (w *ExecutionMessageWriter) WriteToolResult(id, sessionID, runID, toolCallID, outputText string, now *time.Time) (string, error) {
	tcID := toolCallID
	return w.WriteParts(id, sessionID, runID, "tool", []any{map[string]any{"type": "text", "text": outputText}}, &tcID, nil, now)
}

func (w *ExecutionMessageWriter) ListByRunID(runID string) ([]msgentity.ExecutionMessageEntity, error) {
	return w.executionMessageRepository.ListByRunID(runID)
}
