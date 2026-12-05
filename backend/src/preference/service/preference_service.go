package service

import (
	"math"
	"strings"
	"unicode"

	"athena-golang/src/common"
	"athena-golang/src/config"
	orgrepository "athena-golang/src/org/repository"
	prefentity "athena-golang/src/preference/entity"
	prefrepository "athena-golang/src/preference/repository"
	prefmodel "athena-golang/src/preference/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const DefaultMemoryTokenBudget = 800

// PreferenceService 个人工作偏好与显式记忆应用服务。
type PreferenceService struct {
	db            *gorm.DB
	profileRepository *prefrepository.UserWorkProfileRepository
	memoryRepository  *prefrepository.UserMemoryRepository
	userRepository    *orgrepository.UserRepository
}

func NewPreferenceService(
	db *gorm.DB,
	profileRepository *prefrepository.UserWorkProfileRepository,
	memoryRepository *prefrepository.UserMemoryRepository,
	userRepository *orgrepository.UserRepository,
) *PreferenceService {
	return &PreferenceService{
		db:            db,
		profileRepository: profileRepository,
		memoryRepository:  memoryRepository,
		userRepository:    userRepository,
	}
}

func (s *PreferenceService) GetPreferences(userID string) (*prefmodel.UserWorkProfileResponse, error) {
	row, err := s.profileRepository.SelectByUserID(userID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return &prefmodel.UserWorkProfileResponse{
			CustomInstructions: "",
			MemoryEnabled:      true,
			UpdatedAt:          nil,
		}, nil
	}
	t := row.UpdatedAt
	return &prefmodel.UserWorkProfileResponse{
		CustomInstructions: row.CustomInstructions,
		MemoryEnabled:      row.MemoryEnabled,
		UpdatedAt:          &t,
	}, nil
}

func (s *PreferenceService) UpdatePreferences(userID string, customInstructions *string, memoryEnabled *bool) (*prefmodel.UserWorkProfileResponse, error) {
	normInst, err := prefmodel.ValidateCustomInstructions(customInstructions)
	if err != nil {
		return nil, err
	}
	if memoryEnabled == nil {
		return nil, web.ErrUnprocessable("memory_enabled_invalid")
	}
	now := config.NowUTC()
	err = s.db.Transaction(func(tx *gorm.DB) error {
		lockedUser, err := s.userRepository.WithDB(tx).SelectByIDForUpdate(userID)
		if err != nil {
			return err
		}
		if lockedUser == nil {
			return web.ErrUnauthorized("user_not_found")
		}
		pm := s.profileRepository.WithDB(tx)
		existing, err := pm.SelectByUserID(userID)
		if err != nil {
			return err
		}
		if existing == nil {
			return pm.Insert(&prefentity.UserWorkProfileEntity{
				UserID:             userID,
				CustomInstructions: normInst,
				MemoryEnabled:      *memoryEnabled,
				UpdatedAt:          now,
			})
		}
		existing.CustomInstructions = normInst
		existing.MemoryEnabled = *memoryEnabled
		existing.UpdatedAt = now
		return pm.UpdateByID(existing)
	})
	if err != nil {
		return nil, err
	}
	return &prefmodel.UserWorkProfileResponse{
		CustomInstructions: normInst,
		MemoryEnabled:      *memoryEnabled,
		UpdatedAt:          &now,
	}, nil
}

func (s *PreferenceService) ListMemories(userID string) (*prefmodel.UserMemoryListResponse, error) {
	rows, err := s.memoryRepository.ListByUserID(userID)
	if err != nil {
		return nil, err
	}
	items := make([]prefmodel.UserMemoryResponse, 0, len(rows))
	for _, r := range rows {
		items = append(items, toMemoryResponse(r))
	}
	return &prefmodel.UserMemoryListResponse{
		Items: items,
		Total: len(items),
		Limit: prefmodel.MaxUserMemoriesPerUser,
	}, nil
}

func (s *PreferenceService) CreateMemory(userID string, content *string, source prefmodel.UserMemorySource) (*prefmodel.UserMemoryResponse, error) {
	normContent, err := prefmodel.ValidateUserMemoryContent(content)
	if err != nil {
		return nil, err
	}
	if source == "" {
		source = prefmodel.UserMemorySourceManual
	}
	var created prefentity.UserMemoryEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		lockedUser, err := s.userRepository.WithDB(tx).SelectByIDForUpdate(userID)
		if err != nil {
			return err
		}
		if lockedUser == nil {
			return web.ErrUnauthorized("user_not_found")
		}
		if source == prefmodel.UserMemorySourceChatExplicit {
			profile, err := s.profileRepository.WithDB(tx).SelectByUserID(userID)
			if err != nil {
				return err
			}
			if profile != nil && !profile.MemoryEnabled {
				return web.ErrUnprocessable("user_memory_disabled")
			}
		}
		mm := s.memoryRepository.WithDB(tx)
		count, err := mm.CountByUserID(userID)
		if err != nil {
			return err
		}
		if count >= prefmodel.MaxUserMemoriesPerUser {
			return web.ErrConflict("user_memory_limit_reached")
		}
		now := config.NowUTC()
		created = prefentity.UserMemoryEntity{
			ID:        common.NewID("umem"),
			UserID:    userID,
			Content:   normContent,
			Source:    source.Value(),
			CreatedAt: now,
			UpdatedAt: now,
		}
		return mm.Insert(&created)
	})
	if err != nil {
		return nil, err
	}
	resp := toMemoryResponse(created)
	return &resp, nil
}

func (s *PreferenceService) UpdateMemory(userID, memoryID string, content *string) (*prefmodel.UserMemoryResponse, error) {
	normContent, err := prefmodel.ValidateUserMemoryContent(content)
	if err != nil {
		return nil, err
	}
	var updated prefentity.UserMemoryEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		mm := s.memoryRepository.WithDB(tx)
		row, err := mm.SelectByIDAndUserForUpdate(memoryID, userID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("user_memory_not_found")
		}
		row.Content = normContent
		row.UpdatedAt = config.NowUTC()
		if err := mm.UpdateByID(row); err != nil {
			return err
		}
		updated = *row
		return nil
	})
	if err != nil {
		return nil, err
	}
	resp := toMemoryResponse(updated)
	return &resp, nil
}

func (s *PreferenceService) DeleteMemory(userID, memoryID string) error {
	return s.db.Transaction(func(tx *gorm.DB) error {
		mm := s.memoryRepository.WithDB(tx)
		row, err := mm.SelectByIDAndUserForUpdate(memoryID, userID)
		if err != nil {
			return err
		}
		if row == nil {
			return web.ErrNotFound("user_memory_not_found")
		}
		return mm.DeleteByID(row.ID)
	})
}

func (s *PreferenceService) GetPreferenceContext(userID string) (*prefmodel.PreferenceContext, error) {
	profile, err := s.profileRepository.SelectByUserID(userID)
	if err != nil {
		return nil, err
	}
	customInst := ""
	memoryEnabled := true
	if profile != nil {
		customInst = profile.CustomInstructions
		memoryEnabled = profile.MemoryEnabled
	}
	if !memoryEnabled {
		return &prefmodel.PreferenceContext{
			CustomInstructions: customInst,
			MemoryEnabled:      false,
			Memories:           []prefmodel.UserMemoryResponse{},
		}, nil
	}
	rows, err := s.memoryRepository.ListByUserID(userID)
	if err != nil {
		return nil, err
	}
	items := make([]prefmodel.UserMemoryResponse, 0, len(rows))
	for _, r := range rows {
		items = append(items, toMemoryResponse(r))
	}
	return &prefmodel.PreferenceContext{
		CustomInstructions: customInst,
		MemoryEnabled:      true,
		Memories:           items,
	}, nil
}

func (s *PreferenceService) BuildPreferencePromptContext(userID string) (string, error) {
	ctx, err := s.GetPreferenceContext(userID)
	if err != nil {
		return "", err
	}
	customInst := strings.TrimSpace(ctx.CustomInstructions)
	var selectedLines []string
	if ctx.MemoryEnabled && len(ctx.Memories) > 0 {
		usedTokens := 0
		for _, item := range ctx.Memories {
			text := strings.TrimSpace(item.Content)
			if text == "" {
				continue
			}
			line := "- " + text
			candidate := line
			if len(selectedLines) > 0 {
				candidate = "\n" + line
			}
			cost := estimateTokens(candidate)
			if usedTokens+cost > DefaultMemoryTokenBudget {
				break
			}
			selectedLines = append(selectedLines, line)
			usedTokens += cost
		}
	}

	wrappedProfile := common.WrapTag(common.UserWorkProfileTag, customInst)
	wrappedMemories := ""
	if len(selectedLines) > 0 {
		wrappedMemories = common.WrapTag(common.UserExplicitMemoriesTag, strings.Join(selectedLines, "\n"))
	}
	var sections []string
	if wrappedProfile != "" {
		sections = append(sections, wrappedProfile)
	}
	if wrappedMemories != "" {
		sections = append(sections, wrappedMemories)
	}
	return strings.Join(sections, "\n\n"), nil
}

func estimateTokens(text string) int {
	if text == "" {
		return 0
	}
	total := 0.0
	for _, r := range text {
		if unicode.Is(unicode.Han, r) {
			total += 1.5
		} else {
			total += 0.35
		}
	}
	return max(1, int(math.Ceil(total)))
}

func toMemoryResponse(r prefentity.UserMemoryEntity) prefmodel.UserMemoryResponse {
	return prefmodel.UserMemoryResponse{
		ID:        r.ID,
		Content:   r.Content,
		Source:    prefmodel.UserMemorySource(r.Source),
		CreatedAt: r.CreatedAt,
		UpdatedAt: r.UpdatedAt,
	}
}
