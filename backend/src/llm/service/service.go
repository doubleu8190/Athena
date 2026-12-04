package llm

import (
	llmentity "athena-golang/src/llm/entity"
	subagententity "athena-golang/src/subagent/entity"
	"context"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"athena-golang/src/common"
	"athena-golang/src/security/crypto"
)

// ModelProfileDTO 管理员视角的安全模型配置投影（绝不包含 API Key 密文或明文）。
type ModelProfileDTO struct {
	ID                        string    `json:"id"`
	Name                      string    `json:"name"`
	Protocol                  string    `json:"protocol"`
	BaseURL                   string    `json:"base_url"`
	Model                     string    `json:"model"`
	ContextWindowTokens       int       `json:"context_window_tokens"`
	TokenizerEncoding         string    `json:"tokenizer_encoding"`
	SupportsStream            bool      `json:"supports_stream"`
	SupportsTools             bool      `json:"supports_tools"`
	SupportsParallelToolCalls bool      `json:"supports_parallel_tool_calls"`
	MaxOutputTokens           int       `json:"max_output_tokens"`
	RequestTimeoutSeconds     int       `json:"request_timeout_seconds"`
	ExecutionTimeoutSeconds   int       `json:"execution_timeout_seconds"`
	MaxConcurrency            int       `json:"max_concurrency"`
	Temperature               *float64  `json:"temperature"`
	Enabled                   bool      `json:"enabled"`
	VisibleToUsers            bool      `json:"visible_to_users"`
	ScenarioLabel             *string   `json:"scenario_label"`
	ScenarioDescription       *string   `json:"scenario_description"`
	SupportsVision            bool      `json:"supports_vision"`
	Version                   int       `json:"version"`
	HasAPIKey                 bool      `json:"has_api_key"`
	CreatedAt                 time.Time `json:"created_at"`
	UpdatedAt                 time.Time `json:"updated_at"`
}

// UserModelCatalogItem 普通用户可见的脱敏场景化模型条目。
type UserModelCatalogItem struct {
	ID                  string  `json:"id"`
	Name                string  `json:"name"`
	ScenarioLabel       *string `json:"scenario_label"`
	ScenarioDescription *string `json:"scenario_description"`
	SupportsVision      bool    `json:"supports_vision"`
	IsDefault           bool    `json:"is_default"`
}

// CreateProfileInput 创建模型配置入参。
type CreateProfileInput struct {
	Name                      string   `json:"name" binding:"required"`
	Protocol                  string   `json:"protocol"`
	BaseURL                   string   `json:"base_url" binding:"required"`
	Model                     string   `json:"model" binding:"required"`
	APIKey                    string   `json:"api_key" binding:"required"`
	ContextWindowTokens       int      `json:"context_window_tokens" binding:"required"`
	TokenizerEncoding         string   `json:"tokenizer_encoding"`
	SupportsStream            *bool    `json:"supports_stream"`
	SupportsTools             *bool    `json:"supports_tools"`
	SupportsParallelToolCalls *bool    `json:"supports_parallel_tool_calls"`
	MaxOutputTokens           int      `json:"max_output_tokens" binding:"required"`
	RequestTimeoutSeconds     int      `json:"request_timeout_seconds" binding:"required"`
	ExecutionTimeoutSeconds   int      `json:"execution_timeout_seconds" binding:"required"`
	MaxConcurrency            int      `json:"max_concurrency" binding:"required"`
	Temperature               *float64 `json:"temperature"`
	Enabled                   *bool    `json:"enabled"`
	VisibleToUsers            *bool    `json:"visible_to_users"`
	ScenarioLabel             *string  `json:"scenario_label"`
	ScenarioDescription       *string  `json:"scenario_description"`
	SupportsVision            *bool    `json:"supports_vision"`
}

// CompressionPolicyInput 压缩策略入参。
type CompressionPolicyInput struct {
	CompressionModelProfileID string  `json:"compression_model_profile_id" binding:"required"`
	TriggerTokens             int64   `json:"trigger_tokens" binding:"required"`
	RecentRatio               float64 `json:"recent_ratio" binding:"required"`
	RecentTokenCap            int64   `json:"recent_token_cap" binding:"required"`
	SummaryRatio              float64 `json:"summary_ratio" binding:"required"`
	SummaryTokenCap           int64   `json:"summary_token_cap" binding:"required"`
}

// CompressionPolicyDTO 压缩策略响应。
type CompressionPolicyDTO struct {
	ID                        *string    `json:"id"`
	CompressionModelProfileID *string    `json:"compression_model_profile_id"`
	TriggerTokens             *int64     `json:"trigger_tokens"`
	RecentRatio               *float64   `json:"recent_ratio"`
	RecentTokenCap            *int64     `json:"recent_token_cap"`
	SummaryRatio              *float64   `json:"summary_ratio"`
	SummaryTokenCap           *int64     `json:"summary_token_cap"`
	CreatedAt                 *time.Time `json:"created_at"`
}

// ModelProfileService 模型配置与压缩策略管理服务。
type ModelProfileService struct {
	db     *gorm.DB
	cipher *security.SecretCipher
}

// NewModelProfileService 创建模型服务。
func NewModelProfileService(db *gorm.DB, cipher *security.SecretCipher) *ModelProfileService {
	return &ModelProfileService{db: db, cipher: cipher}
}

func ValidateHTTPURL(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	u, err := url.Parse(trimmed)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return "", common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	return trimmed, nil
}

func ValidateProfileBounds(ctxWindow, maxOut, reqTimeout, execTimeout, maxConc int, protocol, encoding string) error {
	if protocol == "" {
		protocol = "chat_completions"
	}
	if protocol != "chat_completions" {
		return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	if encoding != "cl100k_base" && encoding != "o200k_base" {
		return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	if ctxWindow < 1 || maxOut < 1 || reqTimeout < 1 || execTimeout < 1 || maxConc < 1 {
		return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	return nil
}

func toProfileDTO(m llmentity.LLMModelProfileVersion) ModelProfileDTO {
	return ModelProfileDTO{
		ID:                        m.ID,
		Name:                      m.Name,
		Protocol:                  m.Protocol,
		BaseURL:                   m.BaseURL,
		Model:                     m.Model,
		ContextWindowTokens:       m.ContextWindowTokens,
		TokenizerEncoding:         m.TokenizerEncoding,
		SupportsStream:            m.SupportsStream,
		SupportsTools:             m.SupportsTools,
		SupportsParallelToolCalls: m.SupportsParallelToolCalls,
		MaxOutputTokens:           m.MaxOutputTokens,
		RequestTimeoutSeconds:     m.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   m.ExecutionTimeoutSeconds,
		MaxConcurrency:            m.MaxConcurrency,
		Temperature:               m.Temperature,
		Enabled:                   m.Enabled,
		VisibleToUsers:            m.VisibleToUsers,
		ScenarioLabel:             m.ScenarioLabel,
		ScenarioDescription:       m.ScenarioDescription,
		SupportsVision:            m.SupportsVision,
		Version:                   m.Version,
		HasAPIKey:                 len(m.APIKeyCiphertext) > 0,
		CreatedAt:                 m.CreatedAt,
		UpdatedAt:                 m.UpdatedAt,
	}
}

func boolOr(p *bool, def bool) bool {
	if p == nil {
		return def
	}
	return *p
}

// ListWithDefault 列出未软删除的模型配置及默认模型 ID。
func (s *ModelProfileService) ListWithDefault(ctx context.Context) ([]ModelProfileDTO, *string, error) {
	var rows []llmentity.LLMModelProfileVersion
	if err := s.db.WithContext(ctx).
		Where("deleted_at IS NULL").
		Order("created_at ASC, id ASC").
		Find(&rows).Error; err != nil {
		return nil, nil, err
	}
	out := make([]ModelProfileDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toProfileDTO(r))
	}
	var def llmentity.LLMDefaultModelProfile
	var defID *string
	if err := s.db.WithContext(ctx).First(&def, "singleton_id = 1").Error; err == nil {
		defID = &def.ProfileID
	} else if !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil, err
	}
	return out, defID, nil
}

// Create 创建加密存储的模型配置。
func (s *ModelProfileService) Create(ctx context.Context, in CreateProfileInput) (*ModelProfileDTO, error) {
	if s.cipher == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "llm_secret_unavailable")
	}
	name := strings.TrimSpace(in.Name)
	modelName := strings.TrimSpace(in.Model)
	if name == "" || modelName == "" || strings.TrimSpace(in.APIKey) == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	baseURL, err := ValidateHTTPURL(in.BaseURL)
	if err != nil {
		return nil, err
	}
	protocol := in.Protocol
	if protocol == "" || protocol == "openai_compatible" {
		protocol = "chat_completions"
	}
	encoding := in.TokenizerEncoding
	if encoding == "" {
		encoding = "o200k_base"
	}
	if err := ValidateProfileBounds(in.ContextWindowTokens, in.MaxOutputTokens, in.RequestTimeoutSeconds, in.ExecutionTimeoutSeconds, in.MaxConcurrency, protocol, encoding); err != nil {
		return nil, err
	}

	id := common.NewID("llm")
	sealed, err := s.cipher.Seal(id, common.SecretPurposeLLMAPIKey, map[string]string{"api_key": in.APIKey})
	if err != nil {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}

	now := common.NowUTC()
	row := llmentity.LLMModelProfileVersion{
		ID:                        id,
		Name:                      name,
		Protocol:                  protocol,
		BaseURL:                   baseURL,
		Model:                     modelName,
		APIKeyCiphertext:          sealed.Ciphertext,
		APIKeyNonce:               sealed.Nonce,
		APIKeyKeyVersion:          sealed.KeyVersion,
		ContextWindowTokens:       in.ContextWindowTokens,
		TokenizerEncoding:         encoding,
		SupportsStream:            boolOr(in.SupportsStream, true),
		SupportsTools:             boolOr(in.SupportsTools, true),
		SupportsParallelToolCalls: boolOr(in.SupportsParallelToolCalls, false),
		MaxOutputTokens:           in.MaxOutputTokens,
		RequestTimeoutSeconds:     in.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   in.ExecutionTimeoutSeconds,
		MaxConcurrency:            in.MaxConcurrency,
		Temperature:               in.Temperature,
		Enabled:                   boolOr(in.Enabled, true),
		VisibleToUsers:            boolOr(in.VisibleToUsers, true),
		ScenarioLabel:             in.ScenarioLabel,
		ScenarioDescription:       in.ScenarioDescription,
		SupportsVision:            boolOr(in.SupportsVision, false),
		Version:                   1,
		CreatedAt:                 now,
		UpdatedAt:                 now,
	}
	if err := s.db.WithContext(ctx).Create(&row).Error; err != nil {
		return nil, err
	}
	dto := toProfileDTO(row)
	return &dto, nil
}

// Update 局部更新模型配置；支持 expected_version 乐观锁，未传 api_key 时保留原密文。
func (s *ModelProfileService) Update(ctx context.Context, profileID string, rawPatch map[string]any) (*ModelProfileDTO, error) {
	if len(rawPatch) == 0 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
	}
	var out ModelProfileDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var cur llmentity.LLMModelProfileVersion
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND deleted_at IS NULL", profileID).
			First(&cur).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "llm_model_profile_not_found")
			}
			return err
		}

		if evRaw, hasEV := rawPatch["expected_version"]; hasEV && evRaw != nil {
			ev, ok := evRaw.(float64)
			if !ok || int(ev) != cur.Version {
				return common.NewDomainError(http.StatusConflict, "llm_model_profile_conflict")
			}
		}

		updates := map[string]any{
			"version":    cur.Version + 1,
			"updated_at": common.NowUTC(),
		}

		nonNullable := map[string]struct{}{
			"name": {}, "base_url": {}, "model": {}, "context_window_tokens": {},
			"tokenizer_encoding": {}, "supports_stream": {}, "supports_tools": {},
			"supports_parallel_tool_calls": {}, "max_output_tokens": {},
			"request_timeout_seconds": {}, "execution_timeout_seconds": {},
			"max_concurrency": {}, "enabled": {}, "visible_to_users": {}, "supports_vision": {},
		}
		hasUpdatable := false
		for k, v := range rawPatch {
			if k == "expected_version" {
				continue
			}
			hasUpdatable = true
			if _, mustNotNull := nonNullable[k]; mustNotNull && v == nil {
				return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
			}
			switch k {
			case "base_url":
				str, ok := v.(string)
				if !ok {
					return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
				}
				u, err := ValidateHTTPURL(str)
				if err != nil {
					return err
				}
				updates["base_url"] = u
			case "api_key":
				if v != nil {
					str, ok := v.(string)
					if !ok || strings.TrimSpace(str) == "" {
						return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
					}
					if s.cipher == nil {
						return common.NewDomainError(http.StatusServiceUnavailable, "llm_secret_unavailable")
					}
					sealed, err := s.cipher.Seal(cur.ID, common.SecretPurposeLLMAPIKey, map[string]string{"api_key": str})
					if err != nil {
						return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
					}
					updates["api_key_ciphertext"] = sealed.Ciphertext
					updates["api_key_nonce"] = sealed.Nonce
					updates["api_key_key_version"] = sealed.KeyVersion
				}
			case "name", "model", "tokenizer_encoding", "context_window_tokens",
				"supports_stream", "supports_tools", "supports_parallel_tool_calls",
				"max_output_tokens", "request_timeout_seconds", "execution_timeout_seconds",
				"max_concurrency", "temperature", "enabled", "visible_to_users",
				"scenario_label", "scenario_description", "supports_vision":
				updates[k] = v
			}
		}
		if !hasUpdatable {
			return common.NewDomainError(http.StatusUnprocessableEntity, "llm_model_profile_invalid")
		}

		if err := tx.Model(&cur).Updates(updates).Error; err != nil {
			return err
		}
		if err := tx.First(&cur, "id = ?", cur.ID).Error; err != nil {
			return err
		}
		out = toProfileDTO(cur)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// SetEnabled 切换模型配置启用状态。
func (s *ModelProfileService) SetEnabled(ctx context.Context, profileID string, enabled bool) (*ModelProfileDTO, error) {
	var out ModelProfileDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var cur llmentity.LLMModelProfileVersion
		if err := tx.Where("id = ? AND deleted_at IS NULL", profileID).First(&cur).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "llm_model_profile_not_found")
			}
			return err
		}
		if !enabled {
			var defCount int64
			if err := tx.Model(&llmentity.LLMDefaultModelProfile{}).Where("singleton_id = 1 AND profile_id = ?", profileID).Count(&defCount).Error; err != nil {
				return err
			}
			if defCount > 0 {
				return common.NewDomainError(http.StatusConflict, "llm_default_model_cannot_disable")
			}
		}
		now := common.NowUTC()
		if err := tx.Model(&cur).Updates(map[string]any{
			"enabled":    enabled,
			"updated_at": now,
		}).Error; err != nil {
			return err
		}
		cur.Enabled = enabled
		cur.UpdatedAt = now
		out = toProfileDTO(cur)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Delete 软删除未被默认指向、压缩策略或活跃子智能体引用的模型配置。
func (s *ModelProfileService) Delete(ctx context.Context, profileID string) error {
	return s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var cur llmentity.LLMModelProfileVersion
		if err := tx.Where("id = ? AND deleted_at IS NULL", profileID).First(&cur).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "llm_model_profile_not_found")
			}
			return err
		}
		var defCount int64
		if err := tx.Model(&llmentity.LLMDefaultModelProfile{}).Where("singleton_id = 1 AND profile_id = ?", profileID).Count(&defCount).Error; err != nil {
			return err
		}
		if defCount > 0 {
			return common.NewDomainError(http.StatusConflict, "llm_model_profile_in_use")
		}
		var polCount int64
		if err := tx.Table("llm_current_compression_policy cp").
			Joins("JOIN llm_compression_policy_versions pv ON pv.id = cp.policy_version_id").
			Where("cp.singleton_id = 1 AND pv.compression_model_profile_id = ?", profileID).
			Count(&polCount).Error; err != nil {
			return err
		}
		if polCount > 0 {
			return common.NewDomainError(http.StatusConflict, "llm_model_profile_in_use")
		}
		var subCount int64
		if err := tx.Model(&subagententity.Subagent{}).Where("deleted_at IS NULL AND model_profile_id = ?", profileID).Count(&subCount).Error; err != nil {
			return err
		}
		if subCount > 0 {
			return common.NewDomainError(http.StatusConflict, "llm_model_profile_in_use")
		}

		now := common.NowUTC()
		return tx.Model(&cur).Updates(map[string]any{
			"deleted_at": now,
			"enabled":    false,
			"updated_at": now,
		}).Error
	})
}

// SetDefault 将默认模型指向指定的已启用版本。
func (s *ModelProfileService) SetDefault(ctx context.Context, profileID string) (*ModelProfileDTO, error) {
	var out ModelProfileDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var cur llmentity.LLMModelProfileVersion
		if err := tx.Where("id = ? AND deleted_at IS NULL", profileID).First(&cur).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "llm_model_profile_not_found")
			}
			return err
		}
		if !cur.Enabled {
			return common.NewDomainError(http.StatusConflict, "llm_model_profile_disabled")
		}
		row := llmentity.LLMDefaultModelProfile{SingletonID: 1, ProfileID: cur.ID}
		if err := tx.Clauses(clause.OnConflict{
			Columns:   []clause.Column{{Name: "singleton_id"}},
			DoUpdates: clause.AssignmentColumns([]string{"profile_id"}),
		}).Create(&row).Error; err != nil {
			return err
		}
		out = toProfileDTO(cur)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// GetCompressionPolicy 读取当前压缩策略。
func (s *ModelProfileService) GetCompressionPolicy(ctx context.Context) (*CompressionPolicyDTO, error) {
	var ptr llmentity.LLMCurrentCompressionPolicy
	if err := s.db.WithContext(ctx).First(&ptr, "singleton_id = 1").Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return &CompressionPolicyDTO{}, nil
		}
		return nil, err
	}
	var pv llmentity.LLMCompressionPolicyVersion
	if err := s.db.WithContext(ctx).First(&pv, "id = ?", ptr.PolicyVersionID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return &CompressionPolicyDTO{}, nil
		}
		return nil, err
	}
	return &CompressionPolicyDTO{
		ID:                        &pv.ID,
		CompressionModelProfileID: &pv.CompressionModelProfileID,
		TriggerTokens:             &pv.TriggerTokens,
		RecentRatio:               &pv.RecentRatio,
		RecentTokenCap:            &pv.RecentTokenCap,
		SummaryRatio:              &pv.SummaryRatio,
		SummaryTokenCap:           &pv.SummaryTokenCap,
		CreatedAt:                 &pv.CreatedAt,
	}, nil
}

// SetCompressionPolicy 创建并启用新的压缩策略版本。
func (s *ModelProfileService) SetCompressionPolicy(ctx context.Context, in CompressionPolicyInput) (*CompressionPolicyDTO, error) {
	if in.TriggerTokens < 1 || in.RecentTokenCap < 1 || in.SummaryTokenCap < 1 ||
		in.RecentRatio <= 0 || in.RecentRatio > 1 || in.SummaryRatio <= 0 || in.SummaryRatio > 1 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "llm_compression_policy_invalid")
	}
	var out CompressionPolicyDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var prof llmentity.LLMModelProfileVersion
		if err := tx.Where("id = ? AND deleted_at IS NULL", in.CompressionModelProfileID).First(&prof).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "llm_model_profile_not_found")
			}
			return err
		}
		now := common.NowUTC()
		pv := llmentity.LLMCompressionPolicyVersion{
			ID:                        common.NewID("lcp"),
			CompressionModelProfileID: in.CompressionModelProfileID,
			TriggerTokens:             in.TriggerTokens,
			RecentRatio:               in.RecentRatio,
			RecentTokenCap:            in.RecentTokenCap,
			SummaryRatio:              in.SummaryRatio,
			SummaryTokenCap:           in.SummaryTokenCap,
			CreatedAt:                 now,
		}
		if err := tx.Create(&pv).Error; err != nil {
			return err
		}
		cur := llmentity.LLMCurrentCompressionPolicy{SingletonID: 1, PolicyVersionID: pv.ID}
		if err := tx.Clauses(clause.OnConflict{
			Columns:   []clause.Column{{Name: "singleton_id"}},
			DoUpdates: clause.AssignmentColumns([]string{"policy_version_id"}),
		}).Create(&cur).Error; err != nil {
			return err
		}
		out = CompressionPolicyDTO{
			ID:                        &pv.ID,
			CompressionModelProfileID: &pv.CompressionModelProfileID,
			TriggerTokens:             &pv.TriggerTokens,
			RecentRatio:               &pv.RecentRatio,
			RecentTokenCap:            &pv.RecentTokenCap,
			SummaryRatio:              &pv.SummaryRatio,
			SummaryTokenCap:           &pv.SummaryTokenCap,
			CreatedAt:                 &pv.CreatedAt,
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// ListUserCatalog 返回普通用户可见的场景化脱敏模型目录。
func (s *ModelProfileService) ListUserCatalog(ctx context.Context) ([]UserModelCatalogItem, *string, error) {
	var def llmentity.LLMDefaultModelProfile
	var defID *string
	if err := s.db.WithContext(ctx).First(&def, "singleton_id = 1").Error; err == nil {
		defID = &def.ProfileID
	} else if !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil, err
	}

	var rows []llmentity.LLMModelProfileVersion
	if err := s.db.WithContext(ctx).
		Where("deleted_at IS NULL AND enabled = true AND visible_to_users = true").
		Order("created_at ASC, id ASC").
		Find(&rows).Error; err != nil {
		return nil, nil, err
	}

	items := make([]UserModelCatalogItem, 0, len(rows))
	var effectiveDefault *string
	for _, r := range rows {
		isDef := defID != nil && *defID == r.ID
		if isDef {
			effectiveDefault = defID
		}
		items = append(items, UserModelCatalogItem{
			ID:                  r.ID,
			Name:                r.Name,
			ScenarioLabel:       r.ScenarioLabel,
			ScenarioDescription: r.ScenarioDescription,
			SupportsVision:      r.SupportsVision,
			IsDefault:           isDef,
		})
	}
	return items, effectiveDefault, nil
}
