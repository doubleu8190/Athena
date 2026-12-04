package file

import (
	fileentity "athena-golang/src/file/entity"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"mime"
	"net/http"
	"path/filepath"
	"strings"

	"athena-golang/src/common"
	"gorm.io/gorm"
)

func (s *SessionFileService) SaveArtifact(ctx context.Context, sessionID, ownerID, callID string, index int, filename string, data []byte) (*SessionFileDTO, error) {
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	if err := s.ensureSessionOwner(ctx, sessionID, ownerID); err != nil {
		return nil, err
	}
	name := filepath.Base(strings.TrimSpace(strings.ReplaceAll(filename, "\\", "/")))
	if name == "" || name == "." || name == ".." || name == "/" || len(data) > MaxSessionFileBytes ||
		len([]rune(name)) > 255 || strings.ContainsRune(name, 0) {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "file_upload_invalid")
	}
	var existing fileentity.SessionFile
	err := s.db.WithContext(ctx).First(&existing, "session_id = ? AND owner_id = ? AND source_call_id = ? AND output_index = ?", sessionID, ownerID, callID, index).Error
	if err == nil {
		dto := toSessionFileDTO(existing)
		return &dto, nil
	}
	if !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, err
	}
	mimeType, _, _ := strings.Cut(mime.TypeByExtension(filepath.Ext(name)), ";")
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}
	hash := sha256.Sum256(data)
	row := fileentity.SessionFile{
		ID: common.NewID("sfile"), SessionID: sessionID, OwnerID: ownerID, Source: "artifact", Filename: name,
		MimeType: mimeType, SizeBytes: int64(len(data)), SHA256: hex.EncodeToString(hash[:]),
		SourceCallID: &callID, OutputIndex: &index, ExtractionStatus: "none", CreatedAt: common.NowUTC(),
	}
	row.ObjectKey = fmt.Sprintf("session-files/%s/%s", sessionID, row.ID)
	if err := s.store.PutBytes(ctx, row.ObjectKey, data, mimeType); err != nil {
		return nil, err
	}
	if err := s.db.WithContext(ctx).Create(&row).Error; err != nil {
		_ = s.store.DeleteObject(context.WithoutCancel(ctx), row.ObjectKey)
		return nil, err
	}
	dto := toSessionFileDTO(row)
	return &dto, nil
}
