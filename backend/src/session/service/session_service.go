package service

import (
	"strings"
	"unicode"

	"athena-golang/src/common"
	"athena-golang/src/config"
	projrepository "athena-golang/src/project/repository"
	sessentity "athena-golang/src/session/entity"
	sessrepository "athena-golang/src/session/repository"
	sessmodel "athena-golang/src/session/model"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

const (
	MaxSessionTitleLength = 120
	MaxSessionIDLength    = 64
	MaxPageSize           = 100
)

type SessionService struct {
	db            *gorm.DB
	sessionRepository *sessrepository.SessionRepository
	projectRepository *projrepository.ProjectRepository
}

func NewSessionService(
	db *gorm.DB,
	sessionRepository *sessrepository.SessionRepository,
	projectRepository *projrepository.ProjectRepository,
) *SessionService {
	return &SessionService{
		db:            db,
		sessionRepository: sessionRepository,
		projectRepository: projectRepository,
	}
}

func (s *SessionService) Create(ownerID string, req *sessmodel.SessionCreateRequest) (*sessmodel.SessionResponse, error) {
	owner := strings.TrimSpace(ownerID)
	var title, projectID *string
	var err error
	if req != nil {
		title, err = normalizeTitle(req.Title)
		if err != nil {
			return nil, err
		}
		if req.ProjectID != nil {
			pid, err := normalizeProjectID(*req.ProjectID)
			if err != nil {
				return nil, err
			}
			projectID = &pid
		}
	}
	var created sessentity.SessionEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		if projectID != nil {
			p, err := s.projectRepository.WithDB(tx).SelectActiveByIDAndOwnerForShare(*projectID, owner)
			if err != nil {
				return err
			}
			if p == nil {
				return web.ErrNotFound("project_not_found")
			}
		}
		now := config.NowUTC()
		created = sessentity.SessionEntity{
			ID:                  common.NewID("sess"),
			OwnerID:             owner,
			Title:               title,
			ProjectID:           projectID,
			LastMessageSequence: 0,
			CreatedAt:           now,
			UpdatedAt:           now,
		}
		return s.sessionRepository.WithDB(tx).Insert(&created)
	})
	if err != nil {
		return nil, err
	}
	resp := sessmodel.SessionResponseFromEntity(&created)
	return &resp, nil
}

func (s *SessionService) Get(ownerID, sessionID string) (*sessmodel.SessionResponse, error) {
	sid, err := normalizeSessionID(sessionID)
	if err != nil {
		return nil, err
	}
	row, err := s.sessionRepository.SelectActiveByIDAndOwner(sid, strings.TrimSpace(ownerID))
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("session_not_found")
	}
	resp := sessmodel.SessionResponseFromEntity(row)
	return &resp, nil
}

func (s *SessionService) List(ownerID string, page, pageSize int, projectID string, unbound bool, q string) (*sessmodel.SessionListResponse, error) {
	if page < 1 || pageSize < 1 || pageSize > MaxPageSize {
		return nil, web.ErrUnprocessable("invalid_pagination")
	}
	if projectID != "" && unbound {
		return nil, web.ErrUnprocessable("invalid_session_filter")
	}
	if projectID != "" && (strings.TrimSpace(projectID) == "" || len(projectID) > MaxSessionIDLength) {
		return nil, web.ErrUnprocessable("invalid_session_filter")
	}
	if len([]rune(q)) > MaxSessionTitleLength {
		return nil, web.ErrUnprocessable("invalid_session_filter")
	}
	rows, total, err := s.sessionRepository.ListActiveByOwnerPaged(strings.TrimSpace(ownerID), projectID, unbound, strings.TrimSpace(q), page, pageSize)
	if err != nil {
		return nil, err
	}
	items := make([]sessmodel.SessionResponse, 0, len(rows))
	for i := range rows {
		items = append(items, sessmodel.SessionResponseFromEntity(&rows[i]))
	}
	return &sessmodel.SessionListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *SessionService) Update(ownerID, sessionID string, req *sessmodel.SessionUpdateRequest) (*sessmodel.SessionResponse, error) {
	if req == nil || !req.HasAnyField() {
		return nil, web.ErrUnprocessable("session_update_invalid")
	}
	owner := strings.TrimSpace(ownerID)
	sid, err := normalizeSessionID(sessionID)
	if err != nil {
		return nil, err
	}
	var updated sessentity.SessionEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.sessionRepository.WithDB(tx)
		existing, err := sm.SelectActiveByIDAndOwnerForUpdate(sid, owner)
		if err != nil {
			return err
		}
		if existing == nil {
			return web.ErrNotFound("session_not_found")
		}
		var normTitle *string
		if req.HasTitle {
			normTitle, err = normalizeTitle(req.Title)
			if err != nil {
				return err
			}
		}
		var normProjID *string
		if req.HasProjectID && req.ProjectID != nil {
			pid, err := normalizeProjectID(*req.ProjectID)
			if err != nil {
				return err
			}
			normProjID = &pid
		}
		titleChanged := req.HasTitle && !strPtrEqual(normTitle, existing.Title)
		projChanged := req.HasProjectID && !strPtrEqual(normProjID, existing.ProjectID)
		if !titleChanged && !projChanged {
			updated = *existing
			return nil
		}
		if projChanged {
			activeRuns, err := sm.CountActiveRuns(sid)
			if err != nil {
				return err
			}
			if activeRuns > 0 {
				return web.ErrConflict("session_has_active_run")
			}
			if normProjID != nil {
				p, err := s.projectRepository.WithDB(tx).SelectActiveByIDAndOwnerForShare(*normProjID, owner)
				if err != nil {
					return err
				}
				if p == nil {
					return web.ErrNotFound("project_not_found")
				}
			}
			existing.ProjectID = normProjID
		}
		if titleChanged {
			existing.Title = normTitle
		}
		now := config.NowUTC()
		if existing.UpdatedAt.After(now) {
			now = existing.UpdatedAt
		}
		existing.UpdatedAt = now
		updates := map[string]any{"updated_at": now}
		if titleChanged {
			updates["title"] = normTitle
		}
		if projChanged {
			updates["project_id"] = normProjID
		}
		if err := sm.UpdateFields(sid, owner, updates); err != nil {
			return err
		}
		updated = *existing
		return nil
	})
	if err != nil {
		return nil, err
	}
	resp := sessmodel.SessionResponseFromEntity(&updated)
	return &resp, nil
}

func (s *SessionService) Delete(ownerID, sessionID string) error {
	owner := strings.TrimSpace(ownerID)
	sid, err := normalizeSessionID(sessionID)
	if err != nil {
		return err
	}
	return s.db.Transaction(func(tx *gorm.DB) error {
		sm := s.sessionRepository.WithDB(tx)
		existing, err := sm.SelectByIDAndOwnerForUpdate(sid, owner)
		if err != nil {
			return err
		}
		if existing == nil {
			return web.ErrNotFound("session_not_found")
		}
		if existing.DeletedTime != nil {
			return nil
		}
		activeRuns, err := sm.CountActiveRuns(sid)
		if err != nil {
			return err
		}
		if activeRuns > 0 {
			return web.ErrConflict("session_has_active_run")
		}
		now := config.NowUTC()
		nextUpdated := now
		if existing.UpdatedAt.After(nextUpdated) {
			nextUpdated = existing.UpdatedAt
		}
		return sm.UpdateFields(sid, owner, map[string]any{
			"deleted_time": now,
			"updated_at":   nextUpdated,
		})
	})
}

func normalizeSessionID(id string) (string, error) {
	if strings.TrimSpace(id) == "" || len(id) > MaxSessionIDLength {
		return "", web.ErrNotFound("session_not_found")
	}
	return id, nil
}

func normalizeProjectID(id string) (string, error) {
	if strings.TrimSpace(id) == "" || len(id) > MaxSessionIDLength {
		return "", web.ErrNotFound("project_not_found")
	}
	return id, nil
}

func normalizeTitle(title *string) (*string, error) {
	if title == nil {
		return nil, nil
	}
	n := strings.TrimSpace(*title)
	if n == "" || len([]rune(n)) > MaxSessionTitleLength {
		return nil, web.ErrUnprocessable("session_title_invalid")
	}
	for _, r := range n {
		if unicode.IsControl(r) {
			return nil, web.ErrUnprocessable("session_title_invalid")
		}
	}
	return &n, nil
}

func strPtrEqual(a, b *string) bool {
	if a == nil && b == nil {
		return true
	}
	if a == nil || b == nil {
		return false
	}
	return *a == *b
}
