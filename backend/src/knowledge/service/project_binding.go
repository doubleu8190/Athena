package knowledge

import (
	knowledgeentity "athena-golang/src/knowledge/entity"
	projectentity "athena-golang/src/project/entity"
	"context"
	"errors"
	"net/http"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const MaxProjectKnowledgeBases = 20

// ProjectKnowledgeService 项目知识库关联服务。
type ProjectKnowledgeService struct {
	db        *gorm.DB
	knowledge *KnowledgeService
}

// NewProjectKnowledgeService 创建项目知识库关联服务。
func NewProjectKnowledgeService(db *gorm.DB, knowledgeSvc *KnowledgeService) *ProjectKnowledgeService {
	return &ProjectKnowledgeService{db: db, knowledge: knowledgeSvc}
}

func (s *ProjectKnowledgeService) ensureProjectOwner(ctx context.Context, userID, projectID string) error {
	var count int64
	if err := s.db.WithContext(ctx).Model(&projectentity.Project{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", projectID, userID).
		Count(&count).Error; err != nil {
		return err
	}
	if count == 0 {
		return common.NewDomainError(http.StatusNotFound, "project_not_found")
	}
	return nil
}

// List 列出项目已绑定的可读知识库。
func (s *ProjectKnowledgeService) List(ctx context.Context, userID, projectID string) ([]KnowledgeBaseDTO, error) {
	if err := s.ensureProjectOwner(ctx, userID, projectID); err != nil {
		return nil, err
	}
	var baseIDs []string
	if err := s.db.WithContext(ctx).Model(&knowledgeentity.ProjectKnowledgeBase{}).
		Where("project_id = ? AND owner_id = ?", projectID, userID).
		Order("created_at ASC").
		Pluck("knowledge_base_id", &baseIDs).Error; err != nil {
		return nil, err
	}
	out := make([]KnowledgeBaseDTO, 0, len(baseIDs))
	for _, bid := range baseIDs {
		kb, err := s.knowledge.GetBase(ctx, userID, bid)
		if err == nil {
			out = append(out, *kb)
		}
	}
	return out, nil
}

// Bind 绑定知识库到项目（校验项目归属、知识库读权限与 20 个上限）。
func (s *ProjectKnowledgeService) Bind(ctx context.Context, userID, projectID, baseID string) error {
	if err := s.ensureProjectOwner(ctx, userID, projectID); err != nil {
		return err
	}
	if _, err := s.knowledge.ensureReadableBase(ctx, userID, baseID); err != nil {
		return err
	}

	return s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var existing knowledgeentity.ProjectKnowledgeBase
		err := tx.Where("project_id = ? AND knowledge_base_id = ?", projectID, baseID).First(&existing).Error
		if err == nil {
			return nil
		}
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}

		var count int64
		if err := tx.Model(&knowledgeentity.ProjectKnowledgeBase{}).
			Where("project_id = ?", projectID).
			Count(&count).Error; err != nil {
			return err
		}
		if count >= MaxProjectKnowledgeBases {
			return common.NewDomainError(http.StatusConflict, "project_knowledge_limit_reached")
		}
		row := knowledgeentity.ProjectKnowledgeBase{
			ProjectID:       projectID,
			KnowledgeBaseID: baseID,
			OwnerID:         userID,
			CreatedAt:       common.NowUTC(),
		}
		return tx.Clauses(clause.OnConflict{DoNothing: true}).Create(&row).Error
	})
}

// Unbind 解绑项目知识库。
func (s *ProjectKnowledgeService) Unbind(ctx context.Context, userID, projectID, baseID string) error {
	if err := s.ensureProjectOwner(ctx, userID, projectID); err != nil {
		return err
	}
	return s.db.WithContext(ctx).
		Where("project_id = ? AND knowledge_base_id = ? AND owner_id = ?", projectID, baseID, userID).
		Delete(&knowledgeentity.ProjectKnowledgeBase{}).Error
}
