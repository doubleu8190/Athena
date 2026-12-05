package service

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"athena-golang/src/common"
	"athena-golang/src/config"
	fileentity "athena-golang/src/file/entity"
	filerepository "athena-golang/src/file/repository"
	filemodel "athena-golang/src/file/model"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"
	"athena-golang/src/web"

	"golang.org/x/text/unicode/norm"
	"gorm.io/gorm"
)

const (
	MaxSessionFileBytes = int64(50 * 1024 * 1024)
	MaxSessionFiles     = 100
	MaxTextReadLimit    = 64 * 1024
)

var (
	idempotencyKeyPattern = regexp.MustCompile(`^[\x21-\x7e]{1,128}$`)
	controlCharPattern    = regexp.MustCompile(`[\x00-\x1f\x7f]`)
)

var genericMimes = map[string]bool{
	"":                         true,
	"application/octet-stream": true,
	"binary/octet-stream":      true,
}

var safeInlinePreviewMimes = map[string]bool{
	"image/png":  true,
	"image/jpeg": true,
	"image/webp": true,
}

var extractableExtensions = map[string]bool{
	".pdf": true, ".docx": true, ".xlsx": true, ".pptx": true,
}

var safeFallbackTextArtifactExts = map[string]bool{
	".yaml": true, ".yml": true, ".py": true, ".sh": true, ".bash": true,
	".js": true, ".mjs": true, ".cjs": true, ".sql": true, ".xml": true,
}

type typeSpec struct {
	canonicalMime string
	acceptedMimes map[string]bool
}

var textTypes = map[string]typeSpec{
	".txt":  {canonicalMime: "text/plain", acceptedMimes: map[string]bool{"text/plain": true}},
	".csv":  {canonicalMime: "text/csv", acceptedMimes: map[string]bool{"text/csv": true, "text/plain": true, "application/csv": true}},
	".json": {canonicalMime: "application/json", acceptedMimes: map[string]bool{"application/json": true, "text/json": true, "text/plain": true}},
	".md":   {canonicalMime: "text/markdown", acceptedMimes: map[string]bool{"text/markdown": true, "text/plain": true}},
	".log":  {canonicalMime: "text/plain", acceptedMimes: map[string]bool{"text/plain": true}},
}

var binaryTypes = map[string]typeSpec{
	".xlsx": {canonicalMime: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", acceptedMimes: map[string]bool{"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": true, "application/zip": true}},
	".docx": {canonicalMime: "application/vnd.openxmlformats-officedocument.wordprocessingml.document", acceptedMimes: map[string]bool{"application/vnd.openxmlformats-officedocument.wordprocessingml.document": true, "application/zip": true}},
	".pptx": {canonicalMime: "application/vnd.openxmlformats-officedocument.presentationml.presentation", acceptedMimes: map[string]bool{"application/vnd.openxmlformats-officedocument.presentationml.presentation": true, "application/zip": true}},
	".pdf":  {canonicalMime: "application/pdf", acceptedMimes: map[string]bool{"application/pdf": true}},
	".png":  {canonicalMime: "image/png", acceptedMimes: map[string]bool{"image/png": true}},
	".jpg":  {canonicalMime: "image/jpeg", acceptedMimes: map[string]bool{"image/jpeg": true, "image/jpg": true}},
	".jpeg": {canonicalMime: "image/jpeg", acceptedMimes: map[string]bool{"image/jpeg": true, "image/jpg": true}},
	".webp": {canonicalMime: "image/webp", acceptedMimes: map[string]bool{"image/webp": true}},
}

// SessionFileService 会话文件上传、列表、元数据、安全预览、流式下载与文本分片读取服务。
type SessionFileService struct {
	db                *gorm.DB
	sessionFileRepository *filerepository.SessionFileRepository
	sessionRepository     *sessrepository.SessionRepository
	objectStorage     *storage.ObjectStorageService
}

func NewSessionFileService(
	db *gorm.DB,
	sessionFileRepository *filerepository.SessionFileRepository,
	sessionRepository *sessrepository.SessionRepository,
	objectStorage *storage.ObjectStorageService,
) *SessionFileService {
	return &SessionFileService{
		db:                db,
		sessionFileRepository: sessionFileRepository,
		sessionRepository:     sessionRepository,
		objectStorage:     objectStorage,
	}
}

func (s *SessionFileService) Upload(ctx context.Context, sessionID, ownerID, idempotencyKey string, fh *multipart.FileHeader) (*filemodel.SessionFileResponse, error) {
	if !idempotencyKeyPattern.MatchString(idempotencyKey) {
		return nil, web.ErrUnprocessable("file_idempotency_key_invalid")
	}
	if fh == nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	safeFilename, err := SanitizeFilename(fh.Filename)
	if err != nil {
		return nil, err
	}
	if fh.Size < 0 || fh.Size > MaxSessionFileBytes {
		return nil, web.NewDomainError(http.StatusRequestEntityTooLarge, "document_file_too_large")
	}

	tmp, err := os.CreateTemp("", "athena-upload-*.tmp")
	if err != nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)

	src, err := fh.Open()
	if err != nil {
		_ = tmp.Close()
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	written, copyErr := io.Copy(tmp, io.LimitReader(src, MaxSessionFileBytes+1))
	_ = src.Close()
	_ = tmp.Close()
	if copyErr != nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	if written > MaxSessionFileBytes {
		return nil, web.NewDomainError(http.StatusRequestEntityTooLarge, "document_file_too_large")
	}

	declaredMime := fh.Header.Get("Content-Type")
	mimeType, err := validateFileType(tmpPath, safeFilename, declaredMime)
	if err != nil {
		return nil, err
	}
	f, err := os.Open(tmpPath)
	if err != nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	sha256Hex, err := common.SHA256HexReader(f)
	_ = f.Close()
	if err != nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	fingerprint := uploadFingerprint(sessionID, ownerID, safeFilename, mimeType, written, sha256Hex)

	visibleSess, err := s.sessionRepository.SelectActiveByIDAndOwner(sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	if visibleSess == nil {
		return nil, web.ErrNotFound("session_not_found")
	}

	existing, err := s.sessionFileRepository.FindUploadRequest(sessionID, ownerID, idempotencyKey)
	if err != nil {
		return nil, err
	}
	if existing != nil {
		if existing.SHA256 != sha256Hex || existing.Filename != safeFilename {
			return nil, web.ErrConflict("idempotency_conflict")
		}
		resp := filemodel.SessionFileResponseFromEntity(existing)
		return &resp, nil
	}

	fileID := common.NewID("file")
	objectKey := "session-files/" + sha256Hex[:2] + "/" + fileID

	putFile, err := os.Open(tmpPath)
	if err != nil {
		return nil, web.ErrUnprocessable("file_upload_invalid")
	}
	putErr := s.objectStorage.PutStream(ctx, objectKey, putFile, written, mimeType)
	_ = putFile.Close()
	if putErr != nil {
		return nil, putErr
	}

	var published *fileentity.SessionFileEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		lockedSess, err := s.sessionRepository.WithDB(tx).SelectActiveByIDAndOwnerForUpdate(sessionID, ownerID)
		if err != nil {
			return err
		}
		if lockedSess == nil {
			return web.ErrNotFound("session_not_found")
		}
		sfm := s.sessionFileRepository.WithDB(tx)
		ex, err := sfm.FindUploadRequest(sessionID, ownerID, idempotencyKey)
		if err != nil {
			return err
		}
		if ex != nil {
			if ex.RequestFingerprint == nil || *ex.RequestFingerprint != fingerprint {
				return web.ErrConflict("idempotency_conflict")
			}
			published = ex
			return nil
		}
		cnt, err := sfm.CountBySessionID(sessionID)
		if err != nil {
			return err
		}
		if cnt >= MaxSessionFiles {
			return web.ErrConflict("session_file_quota_exceeded")
		}
		ik, fp := idempotencyKey, fingerprint
		e := &fileentity.SessionFileEntity{
			ID:                 fileID,
			SessionID:          sessionID,
			OwnerID:            ownerID,
			Source:             "upload",
			Filename:           safeFilename,
			MimeType:           mimeType,
			SizeBytes:          written,
			SHA256:             sha256Hex,
			ObjectKey:          objectKey,
			IdempotencyKey:     &ik,
			RequestFingerprint: &fp,
			ExtractionStatus:   "none",
			CreatedAt:          config.NowUTC(),
		}
		if err := sfm.Insert(e); err != nil {
			return err
		}
		published = e
		return nil
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objectKey)
		return nil, err
	}
	if published.ID != fileID {
		_ = s.objectStorage.Delete(ctx, objectKey)
	}
	resp := filemodel.SessionFileResponseFromEntity(published)
	return &resp, nil
}

func (s *SessionFileService) SaveArtifact(ctx context.Context, sessionID, ownerID, sourceCallID string, outputIndex int, rawFilename string, content []byte) (*filemodel.SessionFileResponse, error) {
	if strings.TrimSpace(sessionID) == "" || strings.TrimSpace(ownerID) == "" || strings.TrimSpace(sourceCallID) == "" || outputIndex < 0 {
		return nil, web.ErrUnprocessable("file_artifact_invalid")
	}
	if content == nil || int64(len(content)) > MaxSessionFileBytes {
		return nil, web.NewDomainError(http.StatusRequestEntityTooLarge, "document_file_too_large")
	}
	safeFilename, err := SanitizeFilename(rawFilename)
	if err != nil {
		return nil, err
	}
	visibleSess, err := s.sessionRepository.SelectActiveByIDAndOwner(sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	if visibleSess == nil {
		return nil, web.ErrNotFound("session_not_found")
	}
	exBefore, err := s.sessionFileRepository.FindByArtifactOrigin(sourceCallID, outputIndex)
	if err != nil {
		return nil, err
	}
	if exBefore != nil {
		if exBefore.SessionID != sessionID || exBefore.OwnerID != ownerID {
			return nil, web.ErrConflict("artifact_origin_conflict")
		}
		resp := filemodel.SessionFileResponseFromEntity(exBefore)
		return &resp, nil
	}

	mimeType, err := validateArtifactMimeType(safeFilename, content)
	if err != nil {
		return nil, err
	}
	sha256Hex := common.SHA256HexBytes(content)
	fileID := common.NewID("file")
	objectKey := "session-artifacts/" + sha256Hex[:2] + "/" + fileID

	if err := s.objectStorage.PutBytes(ctx, objectKey, content, mimeType); err != nil {
		return nil, err
	}

	var published *fileentity.SessionFileEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		lockedSess, err := s.sessionRepository.WithDB(tx).SelectActiveByIDAndOwnerForUpdate(sessionID, ownerID)
		if err != nil {
			return err
		}
		if lockedSess == nil {
			return web.ErrNotFound("session_not_found")
		}
		sfm := s.sessionFileRepository.WithDB(tx)
		ex, err := sfm.FindByArtifactOrigin(sourceCallID, outputIndex)
		if err != nil {
			return err
		}
		if ex != nil {
			if ex.SessionID != sessionID || ex.OwnerID != ownerID {
				return web.ErrConflict("artifact_origin_conflict")
			}
			published = ex
			return nil
		}
		cnt, err := sfm.CountBySessionID(sessionID)
		if err != nil {
			return err
		}
		if cnt >= MaxSessionFiles {
			return web.ErrConflict("session_file_quota_exceeded")
		}
		scID := sourceCallID
		outIdx := outputIndex
		e := &fileentity.SessionFileEntity{
			ID:               fileID,
			SessionID:        sessionID,
			OwnerID:          ownerID,
			Source:           "artifact",
			Filename:         safeFilename,
			MimeType:         mimeType,
			SizeBytes:        int64(len(content)),
			SHA256:           sha256Hex,
			ObjectKey:        objectKey,
			SourceCallID:     &scID,
			OutputIndex:      &outIdx,
			ExtractionStatus: "none",
			CreatedAt:        config.NowUTC(),
		}
		if err := sfm.Insert(e); err != nil {
			return err
		}
		published = e
		return nil
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objectKey)
		return nil, err
	}
	if published.ID != fileID {
		_ = s.objectStorage.Delete(ctx, objectKey)
	}
	resp := filemodel.SessionFileResponseFromEntity(published)
	return &resp, nil
}

func (s *SessionFileService) List(sessionID, ownerID, afterFileID string, limit int) (*filemodel.SessionFileListResponse, error) {
	if limit < 1 || limit > 100 {
		return nil, web.ErrUnprocessable("session_file_page_invalid")
	}
	visible, err := s.sessionRepository.SelectActiveByIDAndOwner(sessionID, ownerID)
	if err != nil {
		return nil, err
	}
	if visible == nil {
		return nil, web.ErrNotFound("session_not_found")
	}
	var afterCreatedAt *time.Time
	var afterID string
	if afterFileID != "" {
		cursor, err := s.sessionFileRepository.GetByIDAndSessionAndOwner(afterFileID, sessionID, ownerID)
		if err != nil {
			return nil, err
		}
		if cursor == nil {
			return nil, web.ErrUnprocessable("session_file_cursor_invalid")
		}
		t := cursor.CreatedAt
		afterCreatedAt = &t
		afterID = cursor.ID
	}
	fetched, err := s.sessionFileRepository.ListVisible(sessionID, ownerID, afterCreatedAt, afterID, limit+1)
	if err != nil {
		return nil, err
	}
	hasMore := len(fetched) > limit
	pageRows := fetched
	if hasMore {
		pageRows = fetched[:limit]
	}
	items := make([]filemodel.SessionFileResponse, 0, len(pageRows))
	for i := range pageRows {
		items = append(items, filemodel.SessionFileResponseFromEntity(&pageRows[i]))
	}
	var nextAfter *string
	if hasMore && len(items) > 0 {
		id := items[len(items)-1].ID
		nextAfter = &id
	}
	return &filemodel.SessionFileListResponse{Items: items, NextAfterFileID: nextAfter}, nil
}

func (s *SessionFileService) Get(sessionID, ownerID, fileID string) (*filemodel.SessionFileResponse, error) {
	e, err := s.loadVisibleEntity(sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	resp := filemodel.SessionFileResponseFromEntity(e)
	return &resp, nil
}

func (s *SessionFileService) OpenDownload(ctx context.Context, sessionID, ownerID, fileID string) (*filemodel.DownloadedFileStream, error) {
	e, err := s.loadVisibleEntity(sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	rc, err := s.objectStorage.GetStream(ctx, e.ObjectKey)
	if err != nil {
		return nil, err
	}
	return &filemodel.DownloadedFileStream{
		File:   filemodel.SessionFileResponseFromEntity(e),
		Stream: rc,
	}, nil
}

func (s *SessionFileService) OpenPreview(ctx context.Context, sessionID, ownerID, fileID string) (*filemodel.DownloadedFileStream, error) {
	e, err := s.loadVisibleEntity(sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	if !safeInlinePreviewMimes[e.MimeType] {
		return nil, web.NewDomainError(http.StatusUnsupportedMediaType, "file_preview_unsupported")
	}
	rc, err := s.objectStorage.GetStream(ctx, e.ObjectKey)
	if err != nil {
		return nil, err
	}
	return &filemodel.DownloadedFileStream{
		File:   filemodel.SessionFileResponseFromEntity(e),
		Stream: rc,
	}, nil
}

func (s *SessionFileService) ReadText(ctx context.Context, sessionID, ownerID, fileID string, offset int64, limitBytes int) (*filemodel.SessionFileContentResponse, error) {
	if offset < 0 || limitBytes < 1 || limitBytes > MaxTextReadLimit {
		return nil, web.ErrUnprocessable("session_file_range_invalid")
	}
	e, err := s.loadVisibleEntity(sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	ext := strings.ToLower(filepath.Ext(e.Filename))
	fileDTO := filemodel.SessionFileResponseFromEntity(e)

	if _, ok := textTypes[ext]; ok {
		return s.readUTF8Slice(ctx, fileDTO, e.ObjectKey, e.SizeBytes, offset, limitBytes, "raw_text")
	}
	if extractableExtensions[ext] {
		if e.ExtractionStatus == "failed" {
			code := "document_parse_failed"
			if e.ExtractionErrorCode != nil && *e.ExtractionErrorCode != "" {
				code = *e.ExtractionErrorCode
			}
			return nil, web.ErrUnprocessable(code)
		}
		if e.ExtractionStatus != "ready" || e.ExtractedTextKey == nil || e.ExtractedTextBytes == nil {
			return nil, web.NewDomainError(http.StatusUnsupportedMediaType, "file_not_text")
		}
		return s.readUTF8Slice(ctx, fileDTO, *e.ExtractedTextKey, *e.ExtractedTextBytes, offset, limitBytes, "extracted_document")
	}
	return nil, web.NewDomainError(http.StatusUnsupportedMediaType, "file_not_text")
}

func (s *SessionFileService) readUTF8Slice(ctx context.Context, fileDTO filemodel.SessionFileResponse, objectKey string, totalBytes, offset int64, limitBytes int, sourceKind string) (*filemodel.SessionFileContentResponse, error) {
	if offset > totalBytes {
		return nil, web.ErrUnprocessable("file_offset_invalid")
	}
	var chunk []byte
	var err error
	if offset < totalBytes {
		chunk, err = s.objectStorage.GetRange(ctx, objectKey, offset, int64(limitBytes))
		if err != nil {
			return nil, err
		}
	}
	if len(chunk) > 0 && (chunk[0]&0xC0) == 0x80 {
		return nil, web.ErrUnprocessable("file_offset_invalid")
	}
	validLen := len(chunk)
	for validLen > 0 && !utf8.Valid(chunk[:validLen]) {
		if len(chunk)-validLen < 3 {
			validLen--
		} else {
			return nil, web.ErrUnprocessable("file_content_not_text")
		}
	}
	if len(chunk) > 0 && validLen == 0 {
		return nil, web.ErrUnprocessable("file_range_too_small")
	}
	nextOffset := offset + int64(validLen)
	return &filemodel.SessionFileContentResponse{
		File:       fileDTO,
		SourceKind: sourceKind,
		Offset:     offset,
		NextOffset: nextOffset,
		Content:    string(chunk[:validLen]),
		EOF:        nextOffset >= totalBytes,
		HasMore:    nextOffset < totalBytes,
	}, nil
}

func (s *SessionFileService) loadVisibleEntity(sessionID, ownerID, fileID string) (*fileentity.SessionFileEntity, error) {
	e, err := s.sessionFileRepository.GetVisible(sessionID, ownerID, fileID)
	if err != nil {
		return nil, err
	}
	if e == nil {
		return nil, web.ErrNotFound("session_file_not_found")
	}
	return e, nil
}

func SanitizeFilename(rawFilename string) (string, error) {
	normalized := norm.NFC.String(strings.ReplaceAll(rawFilename, `\`, "/"))
	if idx := strings.LastIndex(normalized, "/"); idx >= 0 {
		normalized = normalized[idx+1:]
	}
	base := strings.TrimSpace(normalized)
	if base == "" || base == "." || base == ".." || len([]rune(base)) > 255 || controlCharPattern.MatchString(base) {
		return "", web.ErrUnprocessable("file_name_invalid")
	}
	return base, nil
}

func validateFileType(path, filename, declaredMime string) (string, error) {
	ext := strings.ToLower(filepath.Ext(filename))
	if spec, ok := textTypes[ext]; ok {
		if err := validateDeclaredMime(declaredMime, spec.acceptedMimes); err != nil {
			return "", err
		}
		all, err := os.ReadFile(path)
		if err != nil {
			return "", web.ErrUnprocessable("file_content_mismatch")
		}
		if err := validateTextBytes(ext, all); err != nil {
			return "", err
		}
		return spec.canonicalMime, nil
	}
	spec, ok := binaryTypes[ext]
	if !ok {
		return "", web.ErrUnprocessable("file_type_unsupported")
	}
	if err := validateDeclaredMime(declaredMime, spec.acceptedMimes); err != nil {
		return "", err
	}
	if marker := officeMarkerForExt(ext); marker != "" {
		if err := validateOfficeZip(path, marker); err != nil {
			return "", err
		}
		return spec.canonicalMime, nil
	}
	f, err := os.Open(path)
	if err != nil {
		return "", web.ErrUnprocessable("file_content_mismatch")
	}
	header := make([]byte, 16)
	n, _ := f.Read(header)
	_ = f.Close()
	if !matchesMagicBytes(ext, header[:n]) {
		return "", web.ErrUnprocessable("file_content_mismatch")
	}
	return spec.canonicalMime, nil
}

func validateArtifactMimeType(filename string, content []byte) (string, error) {
	ext := strings.ToLower(filepath.Ext(filename))
	if spec, ok := textTypes[ext]; ok {
		if err := validateTextBytes(ext, content); err != nil {
			return "", err
		}
		return spec.canonicalMime, nil
	}
	if spec, ok := binaryTypes[ext]; ok {
		if marker := officeMarkerForExt(ext); marker != "" {
			if err := validateOfficeZipBytes(content, marker); err != nil {
				return "", err
			}
			return spec.canonicalMime, nil
		}
		if !matchesMagicBytes(ext, content[:min(len(content), 16)]) {
			return "", web.ErrUnprocessable("file_content_mismatch")
		}
		return spec.canonicalMime, nil
	}
	if ext == ".zip" {
		return "application/zip", nil
	}
	if ext == ".tsv" {
		if utf8.Valid(content) {
			return "text/tab-separated-values", nil
		}
		return "application/octet-stream", nil
	}
	if safeFallbackTextArtifactExts[ext] && utf8.Valid(content) {
		return "text/plain", nil
	}
	return "application/octet-stream", nil
}

func validateDeclaredMime(declared string, accepted map[string]bool) error {
	if declared == "" {
		return nil
	}
	normMime := strings.ToLower(strings.TrimSpace(strings.SplitN(declared, ";", 2)[0]))
	if genericMimes[normMime] || accepted[normMime] {
		return nil
	}
	return web.ErrUnprocessable("file_mime_mismatch")
}

func validateTextBytes(ext string, data []byte) error {
	if !utf8.Valid(data) {
		return web.ErrUnprocessable("file_content_mismatch")
	}
	if ext == ".json" {
		var tmp any
		if err := json.Unmarshal(data, &tmp); err != nil {
			return web.ErrUnprocessable("file_content_mismatch")
		}
	}
	return nil
}

func officeMarkerForExt(ext string) string {
	switch ext {
	case ".xlsx":
		return "xl/workbook.xml"
	case ".docx":
		return "word/document.xml"
	case ".pptx":
		return "ppt/presentation.xml"
	default:
		return ""
	}
}

func validateOfficeZip(path, marker string) error {
	r, err := zip.OpenReader(path)
	if err != nil {
		return web.ErrUnprocessable("file_content_mismatch")
	}
	defer r.Close()
	return checkOfficeZipFiles(r.File, marker)
}

func validateOfficeZipBytes(content []byte, marker string) error {
	r, err := zip.NewReader(bytes.NewReader(content), int64(len(content)))
	if err != nil {
		return web.ErrUnprocessable("file_content_mismatch")
	}
	return checkOfficeZipFiles(r.File, marker)
}

func checkOfficeZipFiles(files []*zip.File, marker string) error {
	found := false
	for _, f := range files {
		if strings.HasPrefix(f.Name, "/") || strings.Contains(f.Name, `\`) {
			return web.ErrUnprocessable("file_content_mismatch")
		}
		for _, seg := range strings.Split(f.Name, "/") {
			if seg == ".." {
				return web.ErrUnprocessable("file_content_mismatch")
			}
		}
		if f.Name == marker {
			found = true
		}
	}
	if !found {
		return web.ErrUnprocessable("file_content_mismatch")
	}
	return nil
}

func matchesMagicBytes(ext string, h []byte) bool {
	switch ext {
	case ".pdf":
		return len(h) >= 5 && string(h[:5]) == "%PDF-"
	case ".png":
		return len(h) >= 8 && bytes.Equal(h[:8], []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'})
	case ".jpg", ".jpeg":
		return len(h) >= 3 && h[0] == 0xFF && h[1] == 0xD8 && h[2] == 0xFF
	case ".webp":
		return len(h) >= 12 && string(h[:4]) == "RIFF" && string(h[8:12]) == "WEBP"
	default:
		return false
	}
}

func uploadFingerprint(sessionID, ownerID, filename, mimeType string, sizeBytes int64, sha256 string) string {
	return common.SHA256HexString(fmt.Sprintf("%s\n%s\n%s\n%s\n%d\n%s", sessionID, ownerID, filename, mimeType, sizeBytes, sha256))
}
