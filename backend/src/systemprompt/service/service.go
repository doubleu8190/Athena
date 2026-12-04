package systemprompt

import (
	systempromptentity "athena-golang/src/systemprompt/entity"
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const MaxPromptContentLength = 32000

// PromptCurrent 系统提示词当前生效视图。
type PromptCurrent struct {
	Kind             string    `json:"kind"`
	CurrentVersionID string    `json:"current_version_id"`
	Content          string    `json:"content"`
	CreatedBy        *string   `json:"created_by"`
	CreatedAt        time.Time `json:"created_at"`
}

// PromptVersionSummary 历史版本摘要（不含正文）。
type PromptVersionSummary struct {
	ID                    string    `json:"id"`
	Kind                  string    `json:"kind"`
	CreatedBy             *string   `json:"created_by"`
	CreatedAt             time.Time `json:"created_at"`
	RestoredFromVersionID *string   `json:"restored_from_version_id"`
}

// PromptVersionDetail 历史版本完整详情。
type PromptVersionDetail struct {
	ID                    string    `json:"id"`
	Kind                  string    `json:"kind"`
	Content               string    `json:"content"`
	CreatedBy             *string   `json:"created_by"`
	CreatedAt             time.Time `json:"created_at"`
	RestoredFromVersionID *string   `json:"restored_from_version_id"`
}

// PromptVersionPage 历史版本分页结果。
type PromptVersionPage struct {
	Items    []PromptVersionSummary `json:"items"`
	Total    int64                  `json:"total"`
	Page     int                    `json:"page"`
	PageSize int                    `json:"page_size"`
}

// SystemPromptService 系统提示词版本管理服务。
type SystemPromptService struct {
	db *gorm.DB
}

// NewSystemPromptService 创建系统提示词服务。
func NewSystemPromptService(db *gorm.DB) *SystemPromptService {
	return &SystemPromptService{db: db}
}

func ValidateKind(kind string) error {
	if kind != "main" && kind != "compression" {
		return common.NewDomainError(http.StatusUnprocessableEntity, "invalid_system_prompt_kind")
	}
	return nil
}

func ValidateContent(content string) (string, error) {
	trimmed := strings.TrimSpace(content)
	if trimmed == "" || len([]rune(trimmed)) > MaxPromptContentLength {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "system_prompt_content_invalid")
	}
	return trimmed, nil
}

// GetCurrent 读取指定类别当前生效的系统提示词。
func (s *SystemPromptService) GetCurrent(ctx context.Context, kind string) (*PromptCurrent, error) {
	if err := ValidateKind(kind); err != nil {
		return nil, err
	}
	var setting systempromptentity.SystemPromptSetting
	if err := s.db.WithContext(ctx).First(&setting, "kind = ?", kind).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusServiceUnavailable, "system_prompt_unavailable")
		}
		return nil, err
	}
	var ver systempromptentity.SystemPromptVersion
	if err := s.db.WithContext(ctx).First(&ver, "id = ? AND kind = ?", setting.CurrentVersionID, kind).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusServiceUnavailable, "system_prompt_unavailable")
		}
		return nil, err
	}
	return &PromptCurrent{
		Kind:             kind,
		CurrentVersionID: ver.ID,
		Content:          ver.Content,
		CreatedBy:        ver.CreatedBy,
		CreatedAt:        ver.CreatedAt,
	}, nil
}

// ListVersions 分页读取指定类别历史版本摘要。
func (s *SystemPromptService) ListVersions(ctx context.Context, kind string, page, pageSize int) (*PromptVersionPage, error) {
	if err := ValidateKind(kind); err != nil {
		return nil, err
	}
	if page < 1 {
		page = 1
	}
	if pageSize < 1 || pageSize > 100 {
		pageSize = 20
	}
	var total int64
	if err := s.db.WithContext(ctx).Model(&systempromptentity.SystemPromptVersion{}).Where("kind = ?", kind).Count(&total).Error; err != nil {
		return nil, err
	}
	var rows []systempromptentity.SystemPromptVersion
	if err := s.db.WithContext(ctx).
		Select("id", "kind", "created_by", "created_at", "restored_from_version_id").
		Where("kind = ?", kind).
		Order("created_at DESC, id DESC").
		Offset((page - 1) * pageSize).
		Limit(pageSize).
		Find(&rows).Error; err != nil {
		return nil, err
	}
	items := make([]PromptVersionSummary, 0, len(rows))
	for _, r := range rows {
		items = append(items, PromptVersionSummary{
			ID:                    r.ID,
			Kind:                  r.Kind,
			CreatedBy:             r.CreatedBy,
			CreatedAt:             r.CreatedAt,
			RestoredFromVersionID: r.RestoredFromVersionID,
		})
	}
	return &PromptVersionPage{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

// GetVersion 读取历史版本完整正文。
func (s *SystemPromptService) GetVersion(ctx context.Context, kind, versionID string) (*PromptVersionDetail, error) {
	if err := ValidateKind(kind); err != nil {
		return nil, err
	}
	var ver systempromptentity.SystemPromptVersion
	if err := s.db.WithContext(ctx).First(&ver, "id = ? AND kind = ?", versionID, kind).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "system_prompt_not_found")
		}
		return nil, err
	}
	return &PromptVersionDetail{
		ID:                    ver.ID,
		Kind:                  ver.Kind,
		Content:               ver.Content,
		CreatedBy:             ver.CreatedBy,
		CreatedAt:             ver.CreatedAt,
		RestoredFromVersionID: ver.RestoredFromVersionID,
	}, nil
}

// Save 保存新版本并原子切换当前生效版本。
func (s *SystemPromptService) Save(ctx context.Context, actorID, kind, content, expectedCurrentVersionID string) (*PromptCurrent, error) {
	if err := ValidateKind(kind); err != nil {
		return nil, err
	}
	cleanContent, err := ValidateContent(content)
	if err != nil {
		return nil, err
	}
	return s.createAndSwitch(ctx, actorID, kind, cleanContent, expectedCurrentVersionID, nil)
}

// Restore 基于历史版本内容生成新版本并切换生效。
func (s *SystemPromptService) Restore(ctx context.Context, actorID, kind, sourceVersionID, expectedCurrentVersionID string) (*PromptCurrent, error) {
	if err := ValidateKind(kind); err != nil {
		return nil, err
	}
	var src systempromptentity.SystemPromptVersion
	if err := s.db.WithContext(ctx).First(&src, "id = ? AND kind = ?", sourceVersionID, kind).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "system_prompt_not_found")
		}
		return nil, err
	}
	return s.createAndSwitch(ctx, actorID, kind, src.Content, expectedCurrentVersionID, &src.ID)
}

func (s *SystemPromptService) createAndSwitch(
	ctx context.Context,
	actorID, kind, content, expectedCurrentVersionID string,
	restoredFrom *string,
) (*PromptCurrent, error) {
	var out PromptCurrent
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var setting systempromptentity.SystemPromptSetting
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).First(&setting, "kind = ?", kind).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusServiceUnavailable, "system_prompt_unavailable")
			}
			return err
		}
		if expectedCurrentVersionID != "" && setting.CurrentVersionID != expectedCurrentVersionID {
			return common.NewDomainError(http.StatusConflict, "system_prompt_conflict")
		}
		now := common.NowUTC()
		ver := systempromptentity.SystemPromptVersion{
			ID:                    common.NewID("sysprompt"),
			Kind:                  kind,
			Content:               content,
			CreatedBy:             &actorID,
			CreatedAt:             now,
			RestoredFromVersionID: restoredFrom,
		}
		if err := tx.Create(&ver).Error; err != nil {
			return err
		}
		if err := tx.Model(&setting).Update("current_version_id", ver.ID).Error; err != nil {
			return err
		}
		out = PromptCurrent{
			Kind:             kind,
			CurrentVersionID: ver.ID,
			Content:          ver.Content,
			CreatedBy:        ver.CreatedBy,
			CreatedAt:        ver.CreatedAt,
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}
