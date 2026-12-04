package knowledge

import (
	knowledgeentity "athena-golang/src/knowledge/entity"
	"context"
	"errors"
	"io"
	"net/http"
	"strings"

	"athena-golang/src/common"
	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

func (s *KnowledgeService) RenameDocument(ctx context.Context, userID, baseID, docID, title string) (*KnowledgeDocumentDTO, error) {
	title = strings.TrimSpace(title)
	if title == "" || len([]rune(title)) > 255 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "document_title_invalid")
	}
	if _, err := s.ensureManageableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	updated := s.db.WithContext(ctx).Model(&knowledgeentity.KnowledgeDocument{}).
		Where("id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", docID, baseID).
		Updates(map[string]any{"title": title, "updated_at": common.NowUTC()})
	if updated.Error != nil {
		return nil, updated.Error
	}
	if updated.RowsAffected == 0 {
		return nil, common.NewDomainError(http.StatusNotFound, "document_not_found")
	}
	return s.GetDocument(ctx, userID, baseID, docID)
}

func (s *KnowledgeService) RetryVersion(ctx context.Context, userID, baseID, docID, versionID string) (*KnowledgeVersionDTO, error) {
	if _, err := s.ensureManageableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	var version knowledgeentity.KnowledgeDocumentVersion
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var doc knowledgeentity.KnowledgeDocument
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			First(&doc, "id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", docID, baseID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "document_not_found")
			}
			return err
		}
		if doc.PendingVersionID != nil {
			return common.NewDomainError(http.StatusConflict, "document_update_in_progress")
		}
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			First(&version, "id = ? AND document_id = ?", versionID, docID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return common.NewDomainError(http.StatusNotFound, "version_not_found")
			}
			return err
		}
		if version.State != "failed" {
			return common.NewDomainError(http.StatusUnprocessableEntity, "version_retry_not_allowed")
		}
		now := common.NowUTC()
		if err := tx.Model(&version).Updates(map[string]any{
			"state": "queued", "warnings": common.JSONRaw("[]"), "error_code": nil,
			"chunk_count": 0, "completed_at": nil, "profile_id": s.profileID,
		}).Error; err != nil {
			return err
		}
		if err := tx.Model(&doc).Updates(map[string]any{"pending_version_id": version.ID, "updated_at": now}).Error; err != nil {
			return err
		}
		return tx.Create(&knowledgeentity.KnowledgeJob{
			ID: common.NewID("kjob"), OwnerID: userID, Kind: "index", TargetID: version.ID,
			State: "queued", NextAttemptAt: now, CreatedAt: now, UpdatedAt: now,
		}).Error
	})
	if err != nil {
		return nil, err
	}
	response := toVersionDTO(version)
	return &response, nil
}

type DocumentSource struct {
	Filename  string
	MediaType string
	Size      int64
	Reader    io.ReadCloser
}

func (s *KnowledgeService) OpenSource(ctx context.Context, userID, baseID, docID, versionID string) (*DocumentSource, error) {
	doc, err := s.GetDocument(ctx, userID, baseID, docID)
	if err != nil {
		return nil, err
	}
	var version knowledgeentity.KnowledgeDocumentVersion
	if err := s.db.WithContext(ctx).First(&version, "id = ? AND document_id = ?", versionID, docID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "version_not_found")
		}
		return nil, err
	}
	if version.SourceText != nil {
		return &DocumentSource{
			Filename: doc.Title + ".txt", MediaType: "text/plain; charset=utf-8",
			Size: int64(len(*version.SourceText)), Reader: io.NopCloser(strings.NewReader(*version.SourceText)),
		}, nil
	}
	if version.SourceID == nil {
		return nil, common.NewDomainError(http.StatusNotFound, "document_source_not_found")
	}
	var source knowledgeentity.KnowledgeSource
	if err := s.db.WithContext(ctx).First(&source, "id = ?", *version.SourceID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "document_source_not_found")
		}
		return nil, err
	}
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	reader, _, err := s.store.GetObject(ctx, source.StorageKey)
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	return &DocumentSource{Filename: source.Filename, MediaType: source.MediaType, Size: int64(source.SizeBytes), Reader: reader}, nil
}
