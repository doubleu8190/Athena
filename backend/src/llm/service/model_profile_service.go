package service

import (
	"strings"

	authrepository "athena-golang/src/auth/repository"
	"athena-golang/src/common"
	"athena-golang/src/config"
	llmentity "athena-golang/src/llm/entity"
	llmrepository "athena-golang/src/llm/repository"
	llmmodel "athena-golang/src/llm/model"
	orgrepository "athena-golang/src/org/repository"
	"athena-golang/src/security/crypto"
	secmodel "athena-golang/src/security/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

// ModelProfileService 模型配置版本、默认指针、压缩策略与运行时凭据解封服务。
type ModelProfileService struct {
	db                  *gorm.DB
	profileRepository       *llmrepository.LlmModelProfileVersionRepository
	defaultRepository       *llmrepository.LlmDefaultModelProfileRepository
	policyVersionRepository *llmrepository.LlmCompressionPolicyVersionRepository
	currentPolicyRepository *llmrepository.LlmCurrentCompressionPolicyRepository
	authSessionRepository   *authrepository.AuthSessionRepository
	userRepository          *orgrepository.UserRepository
	secretCipher        *crypto.SecretCipher
}

func NewModelProfileService(
	db *gorm.DB,
	profileRepository *llmrepository.LlmModelProfileVersionRepository,
	defaultRepository *llmrepository.LlmDefaultModelProfileRepository,
	policyVersionRepository *llmrepository.LlmCompressionPolicyVersionRepository,
	currentPolicyRepository *llmrepository.LlmCurrentCompressionPolicyRepository,
	authSessionRepository *authrepository.AuthSessionRepository,
	userRepository *orgrepository.UserRepository,
	secretCipher *crypto.SecretCipher,
) *ModelProfileService {
	return &ModelProfileService{
		db:                  db,
		profileRepository:       profileRepository,
		defaultRepository:       defaultRepository,
		policyVersionRepository: policyVersionRepository,
		currentPolicyRepository: currentPolicyRepository,
		authSessionRepository:   authSessionRepository,
		userRepository:          userRepository,
		secretCipher:        secretCipher,
	}
}

func (s *ModelProfileService) ListWithDefault(actor *secmodel.AuthContext) (*llmmodel.ModelProfileListResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	rows, err := s.profileRepository.ListNotDeleted()
	if err != nil {
		return nil, err
	}
	defaultID, err := s.defaultRepository.SelectActiveDefaultProfileID()
	if err != nil {
		return nil, err
	}
	items := make([]llmmodel.ModelProfileResponse, 0, len(rows))
	for i := range rows {
		items = append(items, llmmodel.ModelProfileResponseFromEntity(&rows[i]))
	}
	var defPtr *string
	if defaultID != "" {
		defPtr = &defaultID
	}
	return &llmmodel.ModelProfileListResponse{Items: items, DefaultProfileID: defPtr}, nil
}

func (s *ModelProfileService) ListUserCatalog() (*llmmodel.UserModelCatalogResponse, error) {
	rows, err := s.profileRepository.ListUserVisibleEnabled()
	if err != nil {
		return nil, err
	}
	rawDefaultID, err := s.defaultRepository.SelectActiveDefaultProfileID()
	if err != nil {
		return nil, err
	}
	var visibleDefaultID *string
	if rawDefaultID != "" {
		for _, r := range rows {
			if r.ID == rawDefaultID {
				id := rawDefaultID
				visibleDefaultID = &id
				break
			}
		}
	}
	items := make([]llmmodel.UserModelCatalogItemResponse, 0, len(rows))
	for _, r := range rows {
		isDef := visibleDefaultID != nil && r.ID == *visibleDefaultID
		items = append(items, llmmodel.UserModelCatalogItemResponse{
			ID:                  r.ID,
			Name:                r.Name,
			ScenarioLabel:       r.ScenarioLabel,
			ScenarioDescription: r.ScenarioDescription,
			IsDefault:           isDef,
			SupportsVision:      r.SupportsVision,
		})
	}
	return &llmmodel.UserModelCatalogResponse{Items: items, DefaultModelID: visibleDefaultID}, nil
}

func (s *ModelProfileService) Create(actor *secmodel.AuthContext, req *llmmodel.ModelProfileCreateRequest) (*llmmodel.ModelProfileResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil || req.ContextWindowTokens == nil || req.MaxOutputTokens == nil {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	tokEnc := "o200k_base"
	if req.TokenizerEncoding != nil {
		tokEnc = *req.TokenizerEncoding
	}
	supportsStream := true
	if req.SupportsStream != nil {
		supportsStream = *req.SupportsStream
	}
	supportsTools := true
	if req.SupportsTools != nil {
		supportsTools = *req.SupportsTools
	}
	supportsParallel := false
	if req.SupportsParallelToolCalls != nil {
		supportsParallel = *req.SupportsParallelToolCalls
	}
	reqTimeout := 120
	if req.RequestTimeoutSeconds != nil {
		reqTimeout = *req.RequestTimeoutSeconds
	}
	execTimeout := 300
	if req.ExecutionTimeoutSeconds != nil {
		execTimeout = *req.ExecutionTimeoutSeconds
	}
	maxConc := 4
	if req.MaxConcurrency != nil {
		maxConc = *req.MaxConcurrency
	}
	visible := true
	if req.VisibleToUsers != nil {
		visible = *req.VisibleToUsers
	}
	supportsVision := false
	if req.SupportsVision != nil {
		supportsVision = *req.SupportsVision
	}

	validated, err := llmmodel.ValidateProfileFields(
		req.Name, req.BaseURL, req.Model, *req.ContextWindowTokens, tokEnc,
		supportsStream, supportsTools, supportsParallel, *req.MaxOutputTokens,
		reqTimeout, execTimeout, maxConc, req.Temperature, true, visible,
		req.ScenarioLabel, req.ScenarioDescription, supportsVision, false,
	)
	if err != nil {
		return nil, err
	}
	if err := llmmodel.ValidateAPIKey(req.APIKey); err != nil {
		return nil, err
	}
	if s.secretCipher == nil {
		return nil, web.ErrUnprocessable("llm_secret_key_missing")
	}
	profileID := common.NewID("llmprof")
	sealed, err := s.secretCipher.Seal(profileID, common.SecretPurposeLLMAPIKey, map[string]string{"api_key": req.APIKey})
	if err != nil {
		return nil, web.ErrUnprocessable("llm_model_credential_invalid")
	}
	now := config.NowUTC()
	row := &llmentity.LlmModelProfileVersionEntity{
		ID:                        profileID,
		Name:                      validated.Name,
		Protocol:                  "chat_completions",
		BaseURL:                   validated.BaseURL,
		Model:                     validated.Model,
		APIKeyCiphertext:          sealed.Ciphertext,
		APIKeyNonce:               sealed.Nonce,
		APIKeyKeyVersion:          sealed.KeyVersion,
		ContextWindowTokens:       validated.ContextWindowTokens,
		TokenizerEncoding:         validated.TokenizerEncoding,
		SupportsStream:            validated.SupportsStream,
		SupportsTools:             validated.SupportsTools,
		SupportsParallelToolCalls: validated.SupportsParallelToolCalls,
		MaxOutputTokens:           validated.MaxOutputTokens,
		RequestTimeoutSeconds:     validated.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   validated.ExecutionTimeoutSeconds,
		MaxConcurrency:            validated.MaxConcurrency,
		Temperature:               validated.Temperature,
		Enabled:                   true,
		VisibleToUsers:            validated.VisibleToUsers,
		ScenarioLabel:             validated.ScenarioLabel,
		ScenarioDescription:       validated.ScenarioDescription,
		SupportsVision:            validated.SupportsVision,
		Version:                   1,
		CreatedAt:                 now,
		UpdatedAt:                 now,
	}
	if err := s.profileRepository.Insert(row); err != nil {
		return nil, err
	}
	resp := llmmodel.ModelProfileResponseFromEntity(row)
	return &resp, nil
}

func (s *ModelProfileService) SetEnabled(actor *secmodel.AuthContext, profileID string, enabled *bool) (*llmmodel.ModelProfileResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if err := validateProfileID(profileID); err != nil {
		return nil, err
	}
	if enabled == nil {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	var updated llmentity.LlmModelProfileVersionEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		pm := s.profileRepository.WithDB(tx)
		row, err := pm.SelectActiveByIDForUpdate(profileID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("llm_model_profile_not_found")
		}
		if !*enabled {
			if err := s.guardAgainstActiveReferences(tx, profileID, false); err != nil {
				return err
			}
		}
		row.Enabled = *enabled
		row.Version = max(1, row.Version) + 1
		row.UpdatedAt = config.NowUTC()
		if err := pm.UpdateByID(row); err != nil {
			return err
		}
		updated = *row
		return nil
	})
	if err != nil {
		return nil, err
	}
	resp := llmmodel.ModelProfileResponseFromEntity(&updated)
	return &resp, nil
}

func (s *ModelProfileService) Update(actor *secmodel.AuthContext, profileID string, patch *llmmodel.ModelProfileUpdatePatch) (*llmmodel.ModelProfileResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if err := validateProfileID(profileID); err != nil {
		return nil, err
	}
	if patch == nil || !patch.HasUpdates() {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	var updated llmentity.LlmModelProfileVersionEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		pm := s.profileRepository.WithDB(tx)
		row, err := pm.SelectActiveByIDForUpdate(profileID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("model_profile_not_found")
		}
		curVer := max(1, row.Version)
		if patch.ExpectedVersion != nil && curVer != *patch.ExpectedVersion {
			return web.ErrConflict("model_profile_version_conflict")
		}
		name := row.Name
		if patch.HasName {
			name = patch.Name
		}
		baseURL := row.BaseURL
		if patch.HasBaseURL {
			baseURL = patch.BaseURL
		}
		modelName := row.Model
		if patch.HasModel {
			modelName = patch.Model
		}
		ctxWin := row.ContextWindowTokens
		if patch.HasContextWindowTokens {
			ctxWin = patch.ContextWindowTokens
		}
		tokEnc := row.TokenizerEncoding
		if patch.HasTokenizerEncoding {
			tokEnc = patch.TokenizerEncoding
		}
		supStream := row.SupportsStream
		if patch.HasSupportsStream {
			supStream = patch.SupportsStream
		}
		supTools := row.SupportsTools
		if patch.HasSupportsTools {
			supTools = patch.SupportsTools
		}
		supParallel := row.SupportsParallelToolCalls
		if patch.HasSupportsParallelTools {
			supParallel = patch.SupportsParallelToolCalls
		}
		maxOut := row.MaxOutputTokens
		if patch.HasMaxOutputTokens {
			maxOut = patch.MaxOutputTokens
		}
		reqTimeout := row.RequestTimeoutSeconds
		if patch.HasRequestTimeoutSeconds {
			reqTimeout = patch.RequestTimeoutSeconds
		}
		execTimeout := row.ExecutionTimeoutSeconds
		if patch.HasExecutionTimeoutSecs {
			execTimeout = patch.ExecutionTimeoutSeconds
		}
		maxConc := row.MaxConcurrency
		if patch.HasMaxConcurrency {
			maxConc = patch.MaxConcurrency
		}
		temp := row.Temperature
		if patch.HasTemperature {
			temp = patch.Temperature
		}
		enabled := row.Enabled
		if patch.HasEnabled {
			enabled = patch.Enabled
		}
		visible := row.VisibleToUsers
		if patch.HasVisibleToUsers {
			visible = patch.VisibleToUsers
		}
		label := row.ScenarioLabel
		if patch.HasScenarioLabel {
			label = patch.ScenarioLabel
		}
		desc := row.ScenarioDescription
		if patch.HasScenarioDescription {
			desc = patch.ScenarioDescription
		}
		vision := row.SupportsVision
		if patch.HasSupportsVision {
			vision = patch.SupportsVision
		}

		merged, err := llmmodel.ValidateProfileFields(
			name, baseURL, modelName, ctxWin, tokEnc, supStream, supTools, supParallel,
			maxOut, reqTimeout, execTimeout, maxConc, temp, enabled, visible, label, desc, vision, true,
		)
		if err != nil {
			return err
		}
		if !merged.Enabled || !merged.SupportsStream || !merged.SupportsTools {
			defRow, err := s.defaultRepository.WithDB(tx).SelectForUpdate()
			if err != nil {
				return err
			}
			if defRow != nil && defRow.ProfileID == profileID {
				return web.ErrConflict("model_profile_in_use_as_default")
			}
		}
		if !merged.Enabled {
			cp, err := s.currentPolicyRepository.WithDB(tx).SelectForUpdate()
			if err != nil {
				return err
			}
			if cp != nil {
				pv, err := s.policyVersionRepository.WithDB(tx).SelectByID(cp.PolicyVersionID)
				if err != nil {
					return err
				}
				if pv != nil && pv.CompressionModelProfileID == profileID {
					return web.ErrConflict("model_profile_in_use_by_compression_policy")
				}
			}
		}
		if patch.HasAPIKey && patch.APIKey != nil {
			if err := llmmodel.ValidateAPIKey(*patch.APIKey); err != nil {
				return err
			}
			if s.secretCipher == nil {
				return web.ErrUnprocessable("llm_secret_key_missing")
			}
			sealed, err := s.secretCipher.Seal(row.ID, common.SecretPurposeLLMAPIKey, map[string]string{"api_key": *patch.APIKey})
			if err != nil {
				return web.ErrUnprocessable("llm_model_credential_invalid")
			}
			row.APIKeyCiphertext = sealed.Ciphertext
			row.APIKeyNonce = sealed.Nonce
			row.APIKeyKeyVersion = sealed.KeyVersion
		}

		row.Name = merged.Name
		row.BaseURL = merged.BaseURL
		row.Model = merged.Model
		row.ContextWindowTokens = merged.ContextWindowTokens
		row.TokenizerEncoding = merged.TokenizerEncoding
		row.SupportsStream = merged.SupportsStream
		row.SupportsTools = merged.SupportsTools
		row.SupportsParallelToolCalls = merged.SupportsParallelToolCalls
		row.MaxOutputTokens = merged.MaxOutputTokens
		row.RequestTimeoutSeconds = merged.RequestTimeoutSeconds
		row.ExecutionTimeoutSeconds = merged.ExecutionTimeoutSeconds
		row.MaxConcurrency = merged.MaxConcurrency
		row.Temperature = merged.Temperature
		row.Enabled = merged.Enabled
		row.VisibleToUsers = merged.VisibleToUsers
		row.ScenarioLabel = merged.ScenarioLabel
		row.ScenarioDescription = merged.ScenarioDescription
		row.SupportsVision = merged.SupportsVision
		row.Version = curVer + 1
		row.UpdatedAt = config.NowUTC()
		if err := pm.UpdateByID(row); err != nil {
			return err
		}
		updated = *row
		return nil
	})
	if err != nil {
		return nil, err
	}
	resp := llmmodel.ModelProfileResponseFromEntity(&updated)
	return &resp, nil
}

func (s *ModelProfileService) Delete(actor *secmodel.AuthContext, profileID string) error {
	if err := s.requireSuperAdmin(actor); err != nil {
		return err
	}
	if err := validateProfileID(profileID); err != nil {
		return err
	}
	return s.db.Transaction(func(tx *gorm.DB) error {
		pm := s.profileRepository.WithDB(tx)
		row, err := pm.SelectActiveByIDForUpdate(profileID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("model_profile_not_found")
		}
		if err := s.guardAgainstActiveReferences(tx, profileID, true); err != nil {
			return err
		}
		now := config.NowUTC()
		row.DeletedAt = &now
		row.Enabled = false
		row.UpdatedAt = now
		row.Version = max(1, row.Version) + 1
		return pm.UpdateByID(row)
	})
}

func (s *ModelProfileService) SetDefault(actor *secmodel.AuthContext, profileID string) (*llmmodel.ModelProfileResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if err := validateProfileID(profileID); err != nil {
		return nil, err
	}
	var row *llmentity.LlmModelProfileVersionEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		var err error
		row, err = s.profileRepository.WithDB(tx).SelectActiveByIDForUpdate(profileID)
		if err != nil {
			return err
		}
		if row == nil || !row.Enabled || !row.SupportsStream || !row.SupportsTools || s.unwrapRuntime(row) == nil {
			return web.ErrNotFound("llm_model_profile_not_found")
		}
		return s.defaultRepository.WithDB(tx).UpsertDefault(profileID)
	})
	if err != nil {
		return nil, err
	}
	resp := llmmodel.ModelProfileResponseFromEntity(row)
	return &resp, nil
}

func (s *ModelProfileService) GetCompressionPolicy(actor *secmodel.AuthContext) (*llmmodel.CompressionPolicyResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	row, err := s.currentPolicyRepository.SelectCurrentPolicyVersion()
	if err != nil {
		return nil, err
	}
	resp := llmmodel.CompressionPolicyResponseFromEntity(row)
	return &resp, nil
}

func (s *ModelProfileService) GetCurrentCompressionPolicyEntity() (*llmentity.LlmCompressionPolicyVersionEntity, error) {
	return s.currentPolicyRepository.SelectCurrentPolicyVersion()
}

func (s *ModelProfileService) GetCompressionPolicyEntity(policyID string) (*llmentity.LlmCompressionPolicyVersionEntity, error) {
	if strings.TrimSpace(policyID) == "" {
		return nil, nil
	}
	return s.policyVersionRepository.SelectByID(policyID)
}

func (s *ModelProfileService) SetCompressionPolicy(actor *secmodel.AuthContext, req *llmmodel.CompressionPolicyRequest) (*llmmodel.CompressionPolicyResponse, error) {
	if err := s.requireSuperAdmin(actor); err != nil {
		return nil, err
	}
	if req == nil {
		return nil, web.ErrUnprocessable("llm_compression_policy_invalid")
	}
	triggerTokens := llmmodel.DefaultTriggerTokens
	if req.TriggerTokens != nil {
		triggerTokens = *req.TriggerTokens
	}
	recentRatio := llmmodel.DefaultRecentRatio
	if req.RecentRatio != nil {
		recentRatio = *req.RecentRatio
	}
	recentCap := llmmodel.DefaultRecentTokenCap
	if req.RecentTokenCap != nil {
		recentCap = *req.RecentTokenCap
	}
	summaryRatio := llmmodel.DefaultSummaryRatio
	if req.SummaryRatio != nil {
		summaryRatio = *req.SummaryRatio
	}
	summaryCap := llmmodel.DefaultSummaryTokenCap
	if req.SummaryTokenCap != nil {
		summaryCap = *req.SummaryTokenCap
	}
	if err := llmmodel.ValidateCompressionPolicy(req.CompressionModelProfileID, triggerTokens, recentCap, summaryCap, recentRatio, summaryRatio); err != nil {
		return nil, err
	}
	var saved llmentity.LlmCompressionPolicyVersionEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		profile, err := s.profileRepository.WithDB(tx).SelectEnabledByIDForShare(req.CompressionModelProfileID)
		if err != nil {
			return err
		}
		if profile == nil || s.unwrapRuntime(profile) == nil {
			return web.ErrNotFound("llm_model_profile_not_found")
		}
		saved = llmentity.LlmCompressionPolicyVersionEntity{
			ID:                        common.NewID("cmpol"),
			CompressionModelProfileID: profile.ID,
			TriggerTokens:             triggerTokens,
			RecentRatio:               recentRatio,
			RecentTokenCap:            recentCap,
			SummaryRatio:              summaryRatio,
			SummaryTokenCap:           summaryCap,
			CreatedAt:                 config.NowUTC(),
		}
		if err := s.policyVersionRepository.WithDB(tx).Insert(&saved); err != nil {
			return err
		}
		return s.currentPolicyRepository.WithDB(tx).UpsertCurrent(saved.ID)
	})
	if err != nil {
		return nil, err
	}
	resp := llmmodel.CompressionPolicyResponseFromEntity(&saved)
	return &resp, nil
}

func (s *ModelProfileService) BuildModelSnapshot(profileID string) (*llmmodel.ModelSnapshot, error) {
	row, err := s.resolveActiveProfileEntity(profileID, true)
	if err != nil {
		return nil, err
	}
	snap := llmmodel.ModelSnapshotFromEntity(row)
	return &snap, nil
}

func (s *ModelProfileService) ResolveRuntimeCredentials(profileID string) (*llmmodel.RuntimeModelProfile, error) {
	row, err := s.resolveActiveProfileEntity(profileID, false)
	if err != nil {
		return nil, err
	}
	rt := s.unwrapRuntime(row)
	if rt == nil {
		return nil, web.ErrUnprocessable("llm_model_credential_invalid")
	}
	return rt, nil
}

func (s *ModelProfileService) resolveActiveProfileEntity(profileID string, requireStreamAndTools bool) (*llmentity.LlmModelProfileVersionEntity, error) {
	targetID := strings.TrimSpace(profileID)
	if targetID == "" {
		defID, err := s.defaultRepository.SelectActiveDefaultProfileID()
		if err != nil {
			return nil, err
		}
		if defID == "" {
			return nil, web.ErrNotFound("llm_model_profile_not_found")
		}
		targetID = defID
	}
	row, err := s.profileRepository.SelectByID(targetID)
	if err != nil {
		return nil, err
	}
	if row == nil || row.DeletedAt != nil || !row.Enabled {
		return nil, web.ErrNotFound("llm_model_profile_not_found")
	}
	if requireStreamAndTools && (!row.SupportsStream || !row.SupportsTools) {
		return nil, web.ErrNotFound("llm_model_profile_not_found")
	}
	return row, nil
}

func (s *ModelProfileService) unwrapRuntime(row *llmentity.LlmModelProfileVersionEntity) *llmmodel.RuntimeModelProfile {
	if row == nil || row.DeletedAt != nil || !row.Enabled || s.secretCipher == nil {
		return nil
	}
	kv := row.APIKeyKeyVersion
	if kv == 0 {
		kv = 1
	}
	secrets, err := s.secretCipher.Open(row.ID, common.SecretPurposeLLMAPIKey, row.APIKeyCiphertext, row.APIKeyNonce, kv)
	if err != nil {
		return nil
	}
	apiKey := strings.TrimSpace(secrets["api_key"])
	if apiKey == "" {
		return nil
	}
	return &llmmodel.RuntimeModelProfile{
		ID:                        row.ID,
		Name:                      row.Name,
		BaseURL:                   row.BaseURL,
		Model:                     row.Model,
		APIKey:                    apiKey,
		ContextWindowTokens:       row.ContextWindowTokens,
		TokenizerEncoding:         row.TokenizerEncoding,
		SupportsStream:            row.SupportsStream,
		SupportsTools:             row.SupportsTools,
		SupportsParallelToolCalls: row.SupportsParallelToolCalls,
		MaxOutputTokens:           row.MaxOutputTokens,
		RequestTimeoutSeconds:     row.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   row.ExecutionTimeoutSeconds,
		MaxConcurrency:            row.MaxConcurrency,
		Temperature:               row.Temperature,
		SupportsVision:            row.SupportsVision,
		Version:                   max(1, row.Version),
	}
}

func (s *ModelProfileService) guardAgainstActiveReferences(tx *gorm.DB, profileID string, checkSubagents bool) error {
	defRow, err := s.defaultRepository.WithDB(tx).SelectForUpdate()
	if err != nil {
		return err
	}
	if defRow != nil && defRow.ProfileID == profileID {
		return web.ErrConflict("model_profile_in_use_as_default")
	}
	cp, err := s.currentPolicyRepository.WithDB(tx).SelectForUpdate()
	if err != nil {
		return err
	}
	if cp != nil {
		pv, err := s.policyVersionRepository.WithDB(tx).SelectByID(cp.PolicyVersionID)
		if err != nil {
			return err
		}
		if pv != nil && pv.CompressionModelProfileID == profileID {
			return web.ErrConflict("model_profile_in_use_by_compression_policy")
		}
	}
	if checkSubagents {
		cnt, err := s.profileRepository.WithDB(tx).CountActiveSubagentsByModelProfileID(profileID)
		if err != nil {
			return err
		}
		if cnt > 0 {
			return web.ErrConflict("model_profile_in_use_by_subagent")
		}
	}
	return nil
}

func (s *ModelProfileService) requireSuperAdmin(actor *secmodel.AuthContext) error {
	if actor == nil || actor.User.Role != secmodel.UserRoleSuperAdmin {
		return web.ErrForbidden("llm_model_profile_forbidden")
	}
	sess, err := s.authSessionRepository.SelectActiveByIDAndUser(actor.SessionID, actor.User.ID, config.NowUTC())
	if err != nil {
		return err
	}
	if sess == nil {
		return web.ErrForbidden("llm_model_profile_forbidden")
	}
	user, err := s.userRepository.SelectActiveByID(actor.User.ID)
	if err != nil {
		return err
	}
	if user == nil || user.Role != secmodel.UserRoleSuperAdmin.Value() {
		return web.ErrForbidden("llm_model_profile_forbidden")
	}
	return nil
}

func validateProfileID(profileID string) error {
	if strings.TrimSpace(profileID) == "" || len(profileID) > 64 {
		return web.ErrUnprocessable("llm_model_profile_invalid")
	}
	return nil
}
