package file

import (
	fileentity "athena-golang/src/file/entity"
	sessionentity "athena-golang/src/session/entity"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"gorm.io/gorm"

	"athena-golang/src/common"
	"athena-golang/src/storage"
)

const (
	MaxSessionFileBytes = 50 * 1024 * 1024
	MaxSessionFileCount = 200
)

var safeInlinePreviewMIME = map[string]struct{}{
	"image/png":  {},
	"image/jpeg": {},
	"image/webp": {},
}

var textExtensions = map[string]struct{}{
	".txt": {}, ".md": {}, ".markdown": {}, ".csv": {}, ".tsv": {},
	".json": {}, ".yaml": {}, ".yml": {}, ".xml": {}, ".log": {},
	".sql": {}, ".py": {}, ".go": {}, ".ts": {}, ".tsx": {}, ".js": {}, ".jsx": {},
}

// SessionFileDTO 会话文件元数据响应。
type SessionFileDTO struct {
	ID               string    `json:"id"`
	SessionID        string    `json:"session_id"`
	Source           string    `json:"source"`
	Filename         string    `json:"filename"`
	Label            *string   `json:"label"`
	MimeType         string    `json:"mime_type"`
	SizeBytes        int64     `json:"size_bytes"`
	SHA256           string    `json:"sha256"`
	SourceCallID     *string   `json:"source_call_id"`
	OutputIndex      *int      `json:"output_index"`
	ExtractionStatus string    `json:"extraction_status"`
	CreatedAt        time.Time `json:"created_at"`
}

// SessionFileListDTO 会话文件分页列表。
type SessionFileListDTO struct {
	Items       []SessionFileDTO `json:"items"`
	HasMore     bool             `json:"has_more"`
	NextAfterID *string          `json:"next_after_file_id"`
}

// SessionFileContentDTO 文本文件分片读取响应。
type SessionFileContentDTO struct {
	FileID     string `json:"file_id"`
	Offset     int    `json:"offset"`
	NextOffset int    `json:"next_offset"`
	TotalBytes int64  `json:"total_bytes"`
	HasMore    bool   `json:"has_more"`
	Content    string `json:"content"`
}

// SessionFileService 会话文件管理服务。
type SessionFileService struct {
	db    *gorm.DB
	store *storage.Client
}

// NewSessionFileService 创建会话文件服务。
func NewSessionFileService(db *gorm.DB, store *storage.Client) *SessionFileService {
	return &SessionFileService{db: db, store: store}
}

func IsSafeInlinePreviewMIME(mimeType string) bool {
	_, ok := safeInlinePreviewMIME[strings.ToLower(strings.TrimSpace(mimeType))]
	return ok
}

func IsTextCandidate(filename, mimeType string) bool {
	mt := strings.ToLower(strings.TrimSpace(strings.Split(mimeType, ";")[0]))
	if strings.HasPrefix(mt, "text/") || mt == "application/json" || mt == "application/xml" || mt == "application/x-yaml" {
		return true
	}
	ext := strings.ToLower(filepath.Ext(filename))
	_, ok := textExtensions[ext]
	return ok
}

func SliceUTF8Bytes(data []byte, offset, limit int) (string, int, bool) {
	if offset < 0 {
		offset = 0
	}
	if offset >= len(data) {
		return "", len(data), false
	}
	end := offset + limit
	if end > len(data) {
		end = len(data)
	}
	// 向后微调边界，避免截断多字节 UTF-8 字符
	for end < len(data) && !utf8.RuneStart(data[end]) {
		end--
	}
	if end <= offset {
		end = min(len(data), offset+limit)
	}
	return string(data[offset:end]), end, end < len(data)
}

func toSessionFileDTO(f fileentity.SessionFile) SessionFileDTO {
	return SessionFileDTO{
		ID:               f.ID,
		SessionID:        f.SessionID,
		Source:           f.Source,
		Filename:         f.Filename,
		Label:            f.Label,
		MimeType:         f.MimeType,
		SizeBytes:        f.SizeBytes,
		SHA256:           f.SHA256,
		SourceCallID:     f.SourceCallID,
		OutputIndex:      f.OutputIndex,
		ExtractionStatus: f.ExtractionStatus,
		CreatedAt:        f.CreatedAt,
	}
}

func (s *SessionFileService) ensureSessionOwner(ctx context.Context, sessionID, userID string) error {
	var count int64
	if err := s.db.WithContext(ctx).Model(&sessionentity.Session{}).
		Where("id = ? AND owner_id = ? AND deleted_time IS NULL", sessionID, userID).
		Count(&count).Error; err != nil {
		return err
	}
	if count == 0 {
		return common.NewDomainError(http.StatusNotFound, "session_not_found")
	}
	return nil
}

// Upload 校验会话归属、读取文件、幂等去重并上传至 MinIO `session-files/` 前缀。
func (s *SessionFileService) Upload(
	ctx context.Context,
	sessionID, ownerID, idempotencyKey, filename, declaredMIME string,
	body io.Reader,
) (*SessionFileDTO, error) {
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	if strings.TrimSpace(idempotencyKey) == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "idempotency_key_required")
	}
	cleanName := filepath.Base(strings.TrimSpace(filename))
	if cleanName == "" || cleanName == "." || cleanName == ".." {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "file_upload_invalid")
	}
	if err := s.ensureSessionOwner(ctx, sessionID, ownerID); err != nil {
		return nil, err
	}

	limited := io.LimitReader(body, MaxSessionFileBytes+1)
	data, err := io.ReadAll(limited)
	if err != nil {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "file_upload_invalid")
	}
	if int64(len(data)) > MaxSessionFileBytes {
		return nil, common.NewDomainError(http.StatusRequestEntityTooLarge, "document_file_too_large")
	}

	sum := sha256.Sum256(data)
	shaHex := hex.EncodeToString(sum[:])
	fpRaw := sha256.Sum256([]byte(fmt.Sprintf("%s:%d:%s", cleanName, len(data), shaHex)))
	fingerprint := hex.EncodeToString(fpRaw[:])

	// 幂等检查
	var existing fileentity.SessionFile
	err = s.db.WithContext(ctx).
		Where("session_id = ? AND owner_id = ? AND idempotency_key = ?", sessionID, ownerID, idempotencyKey).
		First(&existing).Error
	if err == nil {
		if existing.RequestFingerprint != nil && *existing.RequestFingerprint != fingerprint {
			return nil, common.NewDomainError(http.StatusConflict, "idempotency_conflict")
		}
		dto := toSessionFileDTO(existing)
		return &dto, nil
	} else if !errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, err
	}

	var count int64
	if err := s.db.WithContext(ctx).Model(&fileentity.SessionFile{}).Where("session_id = ?", sessionID).Count(&count).Error; err != nil {
		return nil, err
	}
	if count >= MaxSessionFileCount {
		return nil, common.NewDomainError(http.StatusConflict, "session_file_quota_exceeded")
	}

	mimeType := strings.TrimSpace(strings.Split(declaredMIME, ";")[0])
	if mimeType == "" || mimeType == "application/octet-stream" {
		if detected := mime.TypeByExtension(filepath.Ext(cleanName)); detected != "" {
			mimeType = strings.Split(detected, ";")[0]
		} else {
			mimeType = "application/octet-stream"
		}
	}

	fileID := common.NewID("sfile")
	objectKey := fmt.Sprintf("session-files/%s/%s", sessionID, fileID)
	if err := s.store.PutBytes(ctx, objectKey, data, mimeType); err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}

	now := common.NowUTC()
	row := fileentity.SessionFile{
		ID:                 fileID,
		SessionID:          sessionID,
		OwnerID:            ownerID,
		Source:             "upload",
		Filename:           cleanName,
		MimeType:           mimeType,
		SizeBytes:          int64(len(data)),
		SHA256:             shaHex,
		ObjectKey:          objectKey,
		IdempotencyKey:     &idempotencyKey,
		RequestFingerprint: &fingerprint,
		ExtractionStatus:   "none",
		CreatedAt:          now,
	}
	if err := s.db.WithContext(ctx).Create(&row).Error; err != nil {
		_ = s.store.DeleteObject(ctx, objectKey)
		return nil, err
	}
	dto := toSessionFileDTO(row)
	return &dto, nil
}

// List 读取会话文件列表。
func (s *SessionFileService) List(ctx context.Context, sessionID, ownerID, afterFileID string, limit int) (*SessionFileListDTO, error) {
	if err := s.ensureSessionOwner(ctx, sessionID, ownerID); err != nil {
		return nil, err
	}
	if limit < 1 || limit > 100 {
		limit = 50
	}
	q := s.db.WithContext(ctx).Model(&fileentity.SessionFile{}).Where("session_id = ?", sessionID)
	if afterFileID != "" {
		var anchor fileentity.SessionFile
		if err := s.db.WithContext(ctx).Select("created_at", "id").First(&anchor, "id = ? AND session_id = ?", afterFileID, sessionID).Error; err != nil {
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return nil, common.NewDomainError(http.StatusNotFound, "session_file_not_found")
			}
			return nil, err
		}
		q = q.Where("(created_at, id) > (?, ?)", anchor.CreatedAt, anchor.ID)
	}
	var rows []fileentity.SessionFile
	if err := q.Order("created_at ASC, id ASC").Limit(limit + 1).Find(&rows).Error; err != nil {
		return nil, err
	}
	hasMore := len(rows) > limit
	if hasMore {
		rows = rows[:limit]
	}
	items := make([]SessionFileDTO, 0, len(rows))
	for _, r := range rows {
		items = append(items, toSessionFileDTO(r))
	}
	var nextAfter *string
	if hasMore && len(items) > 0 {
		id := items[len(items)-1].ID
		nextAfter = &id
	}
	return &SessionFileListDTO{
		Items:       items,
		HasMore:     hasMore,
		NextAfterID: nextAfter,
	}, nil
}

// GetRecord 获取会话文件数据库记录。
func (s *SessionFileService) GetRecord(ctx context.Context, sessionID, ownerID, fileID string) (*fileentity.SessionFile, error) {
	if err := s.ensureSessionOwner(ctx, sessionID, ownerID); err != nil {
		return nil, err
	}
	var row fileentity.SessionFile
	if err := s.db.WithContext(ctx).First(&row, "id = ? AND session_id = ?", fileID, sessionID).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "session_file_not_found")
		}
		return nil, err
	}
	return &row, nil
}

// OpenDownload 打开 MinIO 对象流。
func (s *SessionFileService) OpenDownload(ctx context.Context, rec *fileentity.SessionFile) (io.ReadCloser, error) {
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	rc, _, err := s.store.GetObject(ctx, rec.ObjectKey)
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	return rc, nil
}

// ReadText 按字节偏移分页读取纯文本或提取文本缓存。
func (s *SessionFileService) ReadText(ctx context.Context, sessionID, ownerID, fileID string, offset, limitBytes int) (*SessionFileContentDTO, error) {
	rec, err := s.GetRecord(ctx, sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	if limitBytes < 1 || limitBytes > 65536 {
		limitBytes = 65536
	}
	key := rec.ObjectKey
	if rec.ExtractedTextKey != nil && *rec.ExtractedTextKey != "" {
		key = *rec.ExtractedTextKey
	} else if !IsTextCandidate(rec.Filename, rec.MimeType) {
		return nil, common.NewDomainError(http.StatusUnsupportedMediaType, "file_not_text")
	}
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	rc, _, err := s.store.GetObject(ctx, key)
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	defer rc.Close()

	data, err := io.ReadAll(io.LimitReader(rc, MaxSessionFileBytes))
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "file_storage_unavailable")
	}
	if !utf8.Valid(data) {
		return nil, common.NewDomainError(http.StatusUnsupportedMediaType, "file_not_text")
	}
	content, nextOff, hasMore := SliceUTF8Bytes(data, offset, limitBytes)
	return &SessionFileContentDTO{
		FileID:     rec.ID,
		Offset:     offset,
		NextOffset: nextOff,
		TotalBytes: int64(len(data)),
		HasMore:    hasMore,
		Content:    content,
	}, nil
}
