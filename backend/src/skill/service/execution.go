package skill

import (
	"context"
	"errors"
	"io"
	"net/http"

	"gorm.io/gorm"

	"athena-golang/src/common"
	skillentity "athena-golang/src/skill/entity"
)

func (s *SkillService) GetExecution(ctx context.Context, actorID, callID string) (*skillentity.SkillExecution, error) {
	var execution skillentity.SkillExecution
	err := s.db.WithContext(ctx).First(&execution, "tool_call_record_id = ?", callID).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, common.NewDomainError(http.StatusNotFound, "skill_execution_not_found")
	}
	if err != nil {
		return nil, err
	}
	skill, err := s.GetByID(ctx, actorID, execution.SkillID, false)
	if err != nil {
		return nil, err
	}
	if skill.Scope == "personal" {
		return nil, common.NewDomainError(http.StatusNotFound, "skill_not_found")
	}
	return &execution, nil
}

func (s *SkillService) OpenExecutionLog(ctx context.Context, actorID, callID string) (io.ReadCloser, error) {
	execution, err := s.GetExecution(ctx, actorID, callID)
	if err != nil {
		return nil, err
	}
	if execution.LogObjectKey == nil || *execution.LogObjectKey == "" {
		return nil, common.NewDomainError(http.StatusNotFound, "skill_execution_log_not_found")
	}
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	stream, _, err := s.store.GetObject(ctx, *execution.LogObjectKey)
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	return stream, nil
}
