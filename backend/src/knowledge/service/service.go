package knowledge

import (
	accessentity "athena-golang/src/access/entity"
	knowledgeentity "athena-golang/src/knowledge/entity"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/pgvector/pgvector-go"
	"gorm.io/gorm"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/knowledge/client"
	"athena-golang/src/knowledge/pipeline"
	"athena-golang/src/storage"
)

const MaxKnowledgeFileBytes = 20 * 1024 * 1024

// KnowledgeBaseDTO 知识库响应。
type KnowledgeBaseDTO struct {
	ID                string                        `json:"id"`
	Name              string                        `json:"name"`
	Description       *string                       `json:"description"`
	VisibilityScope   string                        `json:"visibility_scope"`
	OwnerDepartmentID *string                       `json:"owner_department_id"`
	VisibilityGrants  []access.VisibilityGrantInput `json:"visibility_grants"`
	CreatedAt         time.Time                     `json:"created_at"`
	UpdatedAt         time.Time                     `json:"updated_at"`
}

// KnowledgeDocumentDTO 文档摘要。
type KnowledgeDocumentDTO struct {
	ID               string               `json:"id"`
	KnowledgeBaseID  string               `json:"knowledge_base_id"`
	Title            string               `json:"title"`
	ActiveVersionID  *string              `json:"active_version_id"`
	PendingVersionID *string              `json:"pending_version_id"`
	CreatedAt        time.Time            `json:"created_at"`
	UpdatedAt        time.Time            `json:"updated_at"`
	LatestVersion    *KnowledgeVersionDTO `json:"latest_version"`
}

// KnowledgeVersionDTO 文档版本详情。
type KnowledgeVersionDTO struct {
	ID          string     `json:"id"`
	DocumentID  string     `json:"document_id"`
	SourceID    *string    `json:"source_id"`
	ProfileID   string     `json:"profile_id"`
	State       string     `json:"state"`
	ErrorCode   *string    `json:"error_code"`
	Warnings    []string   `json:"warnings"`
	ChunkCount  int        `json:"chunk_count"`
	CreatedAt   time.Time  `json:"created_at"`
	CompletedAt *time.Time `json:"completed_at"`
}

// KnowledgeImportDTO 导入响应。
type KnowledgeImportDTO struct {
	Document KnowledgeDocumentDTO `json:"document"`
	Version  KnowledgeVersionDTO  `json:"version"`
}

// KnowledgeSearchHit 混合检索命中切片（兼容前端 KnowledgeSearchHit 与内部上下文组装）。
type KnowledgeSearchHit struct {
	ChunkID         string           `json:"chunk_id"`
	ChunkIDs        []string         `json:"chunk_ids"`
	DocumentID      string           `json:"document_id"`
	VersionID       string           `json:"version_id"`
	KnowledgeBaseID string           `json:"knowledge_base_id"`
	Title           string           `json:"title"`
	DocumentTitle   string           `json:"document_title"`
	Text            string           `json:"text"`
	Content         string           `json:"content"`
	Locators        []map[string]any `json:"locators"`
	Locator         map[string]any   `json:"locator"`
	Channels        []string         `json:"channels"`
	Score           float64          `json:"score"`
}

// KnowledgeService 知识库管理与混合检索服务。
type KnowledgeService struct {
	db               *gorm.DB
	store            *storage.Client
	access           *access.AccessPolicyService
	embedder         *embedding.Client
	tokenizer        *parser.ChineseTokenizer
	semanticMinScore float64
	profileID        string
	rerank           *rerankClient
}

// NewKnowledgeService 创建知识库服务。
func NewKnowledgeService(
	db *gorm.DB,
	store *storage.Client,
	accessSvc *access.AccessPolicyService,
	embedder *embedding.Client,
	tokenizer *parser.ChineseTokenizer,
	semanticMinScore float64,
	profileID string,
) *KnowledgeService {
	if tokenizer == nil {
		tokenizer = parser.NewChineseTokenizer()
	}
	if profileID == "" {
		profileID = "openai_compatible:BAAI/bge-m3:1024"
	}
	return &KnowledgeService{
		db:               db,
		store:            store,
		access:           accessSvc,
		embedder:         embedder,
		tokenizer:        tokenizer,
		semanticMinScore: semanticMinScore,
		profileID:        profileID,
	}
}

func (s *KnowledgeService) loadBaseGrants(ctx context.Context, baseID string) []access.VisibilityGrantInput {
	var rows []accessentity.ResourceVisibilityGrant
	if err := s.db.WithContext(ctx).
		Where("resource_type = ? AND resource_id = ?", string(access.ResourceKnowledgeBase), baseID).
		Find(&rows).Error; err != nil {
		return nil
	}
	out := make([]access.VisibilityGrantInput, 0, len(rows))
	for _, r := range rows {
		out = append(out, access.VisibilityGrantInput{
			TargetType:            access.GrantTargetType(r.TargetType),
			TargetID:              r.TargetID,
			IncludeSubdepartments: r.IncludeSubdepartments,
		})
	}
	return out
}

func (s *KnowledgeService) toBaseDTO(ctx context.Context, kb knowledgeentity.KnowledgeBase) KnowledgeBaseDTO {
	grants := s.loadBaseGrants(ctx, kb.ID)
	if grants == nil {
		grants = []access.VisibilityGrantInput{}
	}
	return KnowledgeBaseDTO{
		ID:                kb.ID,
		Name:              kb.Name,
		Description:       kb.Description,
		VisibilityScope:   kb.VisibilityScope,
		OwnerDepartmentID: kb.OwnerDepartmentID,
		VisibilityGrants:  grants,
		CreatedAt:         kb.CreatedAt,
		UpdatedAt:         kb.UpdatedAt,
	}
}

func toDocDTO(d knowledgeentity.KnowledgeDocument) KnowledgeDocumentDTO {
	return KnowledgeDocumentDTO{
		ID:               d.ID,
		KnowledgeBaseID:  d.KnowledgeBaseID,
		Title:            d.Title,
		ActiveVersionID:  d.ActiveVersionID,
		PendingVersionID: d.PendingVersionID,
		CreatedAt:        d.CreatedAt,
		UpdatedAt:        d.UpdatedAt,
	}
}

func toVersionDTO(v knowledgeentity.KnowledgeDocumentVersion) KnowledgeVersionDTO {
	var warns []string
	if len(v.Warnings) > 0 {
		_ = json.Unmarshal(v.Warnings, &warns)
	}
	if warns == nil {
		warns = []string{}
	}
	return KnowledgeVersionDTO{
		ID:          v.ID,
		DocumentID:  v.DocumentID,
		SourceID:    v.SourceID,
		ProfileID:   v.ProfileID,
		State:       v.State,
		ErrorCode:   v.ErrorCode,
		Warnings:    warns,
		ChunkCount:  v.ChunkCount,
		CreatedAt:   v.CreatedAt,
		CompletedAt: v.CompletedAt,
	}
}

func (s *KnowledgeService) ensureReadableBase(ctx context.Context, userID, baseID string) (*knowledgeentity.KnowledgeBase, error) {
	var kb knowledgeentity.KnowledgeBase
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_time IS NULL", baseID).First(&kb).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "knowledge_base_not_found")
		}
		return nil, err
	}
	ok, err := s.access.CanReadTarget(ctx, userID, access.ResourceAccessTarget{
		ResourceType:      access.ResourceKnowledgeBase,
		ResourceID:        kb.ID,
		VisibilityScope:   access.VisibilityScope(kb.VisibilityScope),
		OwnerID:           &kb.OwnerID,
		OwnerDepartmentID: kb.OwnerDepartmentID,
	}, nil)
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, common.NewDomainError(http.StatusForbidden, "knowledge_permission_denied")
	}
	return &kb, nil
}

func (s *KnowledgeService) ensureManageableBase(ctx context.Context, userID, baseID string) (*knowledgeentity.KnowledgeBase, error) {
	var kb knowledgeentity.KnowledgeBase
	if err := s.db.WithContext(ctx).Where("id = ? AND deleted_time IS NULL", baseID).First(&kb).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "knowledge_base_not_found")
		}
		return nil, err
	}
	ok, err := s.access.CanManageResource(ctx, userID, access.ResourceAccessTarget{
		ResourceType:      access.ResourceKnowledgeBase,
		ResourceID:        kb.ID,
		VisibilityScope:   access.VisibilityScope(kb.VisibilityScope),
		OwnerID:           &kb.OwnerID,
		OwnerDepartmentID: kb.OwnerDepartmentID,
	}, nil)
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, common.NewDomainError(http.StatusForbidden, "knowledge_permission_denied")
	}
	return &kb, nil
}

// CreateBase 创建知识库（company/department/personal）。
func (s *KnowledgeService) CreateBase(
	ctx context.Context,
	actorID, name string,
	description *string,
	scope access.VisibilityScope,
	ownerDeptID *string,
	grants []access.VisibilityGrantInput,
) (*KnowledgeBaseDTO, error) {
	cleanName := strings.TrimSpace(name)
	if cleanName == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "knowledge_name_invalid")
	}
	if scope == "" {
		scope = access.VisibilityPersonal
	}
	snap, err := s.access.GetUserSnapshot(ctx, actorID)
	if err != nil {
		return nil, err
	}
	normDept, normGrants, err := s.access.ValidateAndNormalizeVisibility(ctx, access.ResourceKnowledgeBase, scope, ownerDeptID, grants)
	if err != nil {
		return nil, err
	}
	if !access.EvaluateCanManage(snap, access.ResourceKnowledgeBase, scope, &actorID, normDept) {
		return nil, common.NewDomainError(http.StatusForbidden, "knowledge_permission_denied")
	}

	now := common.NowUTC()
	kb := knowledgeentity.KnowledgeBase{
		ID:                common.NewID("kb"),
		OwnerID:           actorID,
		Name:              cleanName,
		Description:       description,
		VisibilityScope:   string(scope),
		OwnerDepartmentID: normDept,
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	err = s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if err := tx.Create(&kb).Error; err != nil {
			return err
		}
		return s.access.ReplaceResourceGrants(ctx, tx, access.ResourceKnowledgeBase, kb.ID, normGrants)
	})
	if err != nil {
		return nil, err
	}
	dto := s.toBaseDTO(ctx, kb)
	return &dto, nil
}

// ListBases 列出当前用户有读权限的知识库。
func (s *KnowledgeService) ListBases(ctx context.Context, userID string) ([]KnowledgeBaseDTO, error) {
	snap, err := s.access.GetUserSnapshot(ctx, userID)
	if err != nil {
		return nil, err
	}
	var rows []knowledgeentity.KnowledgeBase
	if err := s.db.WithContext(ctx).Where("deleted_time IS NULL").Order("updated_at DESC, id DESC").Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]KnowledgeBaseDTO, 0)
	for _, r := range rows {
		ok, err := s.access.CanReadTarget(ctx, userID, access.ResourceAccessTarget{
			ResourceType:      access.ResourceKnowledgeBase,
			ResourceID:        r.ID,
			VisibilityScope:   access.VisibilityScope(r.VisibilityScope),
			OwnerID:           &r.OwnerID,
			OwnerDepartmentID: r.OwnerDepartmentID,
		}, snap)
		if err != nil {
			return nil, err
		}
		if ok {
			out = append(out, s.toBaseDTO(ctx, r))
		}
	}
	return out, nil
}

// GetBase 获取单个知识库。
func (s *KnowledgeService) GetBase(ctx context.Context, userID, baseID string) (*KnowledgeBaseDTO, error) {
	kb, err := s.ensureReadableBase(ctx, userID, baseID)
	if err != nil {
		return nil, err
	}
	dto := s.toBaseDTO(ctx, *kb)
	return &dto, nil
}

// PatchBase 更新知识库元数据。
func (s *KnowledgeService) PatchBase(ctx context.Context, userID, baseID string, patch map[string]any) (*KnowledgeBaseDTO, error) {
	kb, err := s.ensureManageableBase(ctx, userID, baseID)
	if err != nil {
		return nil, err
	}
	updates := map[string]any{"updated_at": common.NowUTC()}
	if v, ok := patch["name"].(string); ok && strings.TrimSpace(v) != "" {
		updates["name"] = strings.TrimSpace(v)
	}
	if v, ok := patch["description"]; ok {
		updates["description"] = v
	}
	if err := s.db.WithContext(ctx).Model(kb).Updates(updates).Error; err != nil {
		return nil, err
	}
	return s.GetBase(ctx, userID, baseID)
}

// DeleteBase 软删除知识库。
func (s *KnowledgeService) DeleteBase(ctx context.Context, userID, baseID string) error {
	kb, err := s.ensureManageableBase(ctx, userID, baseID)
	if err != nil {
		return err
	}
	now := common.NowUTC()
	return s.db.WithContext(ctx).Model(kb).Updates(map[string]any{
		"deleted_time": now,
		"updated_at":   now,
	}).Error
}

// ImportTextDocument 导入纯文本知识文档并入队异步解析。
func (s *KnowledgeService) ImportTextDocument(ctx context.Context, userID, baseID, docID, title, text, idempotencyKey string) (*KnowledgeImportDTO, error) {
	if _, err := s.ensureManageableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	cleanText := strings.TrimSpace(text)
	if cleanText == "" {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "knowledge_text_empty")
	}
	cleanTitle := strings.TrimSpace(title)
	if cleanTitle == "" {
		cleanTitle = "未命名文档"
	}
	sum := sha256.Sum256([]byte(cleanText))
	contentHash := hex.EncodeToString(sum[:])

	return s.enqueueDocumentVersion(ctx, userID, baseID, docID, cleanTitle, nil, &cleanText, contentHash, idempotencyKey)
}

// ImportFileDocument 导入文件到 MinIO 并入队异步解析。
func (s *KnowledgeService) ImportFileDocument(ctx context.Context, userID, baseID, docID, title, filename, mediaType, idempotencyKey string, body io.Reader) (*KnowledgeImportDTO, error) {
	if s.store == nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "knowledge_storage_unavailable")
	}
	if _, err := s.ensureManageableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	data, err := io.ReadAll(io.LimitReader(body, MaxKnowledgeFileBytes+1))
	if err != nil {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "knowledge_file_invalid")
	}
	if len(data) == 0 || len(data) > MaxKnowledgeFileBytes {
		return nil, common.NewDomainError(http.StatusRequestEntityTooLarge, "knowledge_file_size_invalid")
	}

	cleanName := filepath.Base(strings.TrimSpace(filename))
	sum := sha256.Sum256(data)
	shaHex := hex.EncodeToString(sum[:])

	srcID := common.NewID("ksrc")
	objKey := fmt.Sprintf("knowledge/%s/%s/%s", baseID, srcID, cleanName)
	if err := s.store.PutBytes(ctx, objKey, data, mediaType); err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "knowledge_storage_unavailable")
	}

	src := knowledgeentity.KnowledgeSource{
		ID:         srcID,
		OwnerID:    userID,
		StorageKey: objKey,
		Filename:   cleanName,
		MediaType:  mediaType,
		SizeBytes:  len(data),
		SHA256:     shaHex,
		CreatedAt:  common.NowUTC(),
	}
	if err := s.db.WithContext(ctx).Create(&src).Error; err != nil {
		_ = s.store.DeleteObject(ctx, objKey)
		return nil, err
	}
	if strings.TrimSpace(title) == "" {
		title = cleanName
	}
	return s.enqueueDocumentVersion(ctx, userID, baseID, docID, strings.TrimSpace(title), &src.ID, nil, shaHex, idempotencyKey)
}

func (s *KnowledgeService) enqueueDocumentVersion(
	ctx context.Context,
	userID, baseID, existingDocID, title string,
	sourceID *string,
	sourceText *string,
	contentHash, idempotencyKey string,
) (*KnowledgeImportDTO, error) {
	if idempotencyKey == "" {
		idempotencyKey = common.NewID("kreq")
	}
	var out KnowledgeImportDTO
	err := s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var existingReq knowledgeentity.KnowledgeRequest
		op := "create"
		if existingDocID != "" {
			op = "version"
		}
		err := tx.Where("owner_id = ? AND operation = ? AND request_key = ?", userID, op, idempotencyKey).
			First(&existingReq).Error
		if err == nil {
			if existingReq.RequestHash != contentHash {
				return common.NewDomainError(http.StatusConflict, "idempotency_conflict")
			}
			var doc knowledgeentity.KnowledgeDocument
			var ver knowledgeentity.KnowledgeDocumentVersion
			if err := tx.First(&doc, "id = ?", existingReq.DocumentID).Error; err != nil {
				return err
			}
			if err := tx.First(&ver, "id = ?", existingReq.VersionID).Error; err != nil {
				return err
			}
			out = KnowledgeImportDTO{Document: toDocDTO(doc), Version: toVersionDTO(ver)}
			return nil
		} else if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}

		now := common.NowUTC()
		var doc knowledgeentity.KnowledgeDocument
		verID := common.NewID("kver")
		if existingDocID != "" {
			if err := tx.Where("id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", existingDocID, baseID).First(&doc).Error; err != nil {
				if errors.Is(err, gorm.ErrRecordNotFound) {
					return common.NewDomainError(http.StatusNotFound, "knowledge_document_not_found")
				}
				return err
			}
			if err := tx.Model(&doc).Updates(map[string]any{
				"pending_version_id": verID,
				"updated_at":         now,
			}).Error; err != nil {
				return err
			}
			doc.PendingVersionID = &verID
		} else {
			doc = knowledgeentity.KnowledgeDocument{
				ID:               common.NewID("kdoc"),
				OwnerID:          userID,
				KnowledgeBaseID:  baseID,
				Title:            title,
				PendingVersionID: &verID,
				CreatedAt:        now,
				UpdatedAt:        now,
			}
			if err := tx.Create(&doc).Error; err != nil {
				return err
			}
		}

		ver := knowledgeentity.KnowledgeDocumentVersion{
			ID:          verID,
			DocumentID:  doc.ID,
			OwnerID:     userID,
			SourceID:    sourceID,
			SourceText:  sourceText,
			ContentHash: contentHash,
			ProfileID:   s.profileID,
			State:       "queued",
			Warnings:    common.JSONRaw("[]"),
			ChunkCount:  0,
			CreatedAt:   now,
		}
		if err := tx.Create(&ver).Error; err != nil {
			return err
		}

		job := knowledgeentity.KnowledgeJob{
			ID:            common.NewID("kjob"),
			OwnerID:       userID,
			Kind:          "index",
			TargetID:      ver.ID,
			State:         "queued",
			Attempt:       0,
			FencingToken:  0,
			NextAttemptAt: now,
			CreatedAt:     now,
			UpdatedAt:     now,
		}
		if err := tx.Create(&job).Error; err != nil {
			return err
		}

		req := knowledgeentity.KnowledgeRequest{
			OwnerID:     userID,
			Operation:   op,
			RequestKey:  idempotencyKey,
			RequestHash: contentHash,
			DocumentID:  doc.ID,
			VersionID:   ver.ID,
			CreatedAt:   now,
		}
		if err := tx.Create(&req).Error; err != nil {
			return err
		}

		out = KnowledgeImportDTO{Document: toDocDTO(doc), Version: toVersionDTO(ver)}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

func (s *KnowledgeService) loadLatestVersion(ctx context.Context, d knowledgeentity.KnowledgeDocument) *KnowledgeVersionDTO {
	var verID string
	if d.PendingVersionID != nil && *d.PendingVersionID != "" {
		verID = *d.PendingVersionID
	} else if d.ActiveVersionID != nil && *d.ActiveVersionID != "" {
		verID = *d.ActiveVersionID
	}
	var v knowledgeentity.KnowledgeDocumentVersion
	var err error
	if verID != "" {
		err = s.db.WithContext(ctx).First(&v, "id = ?", verID).Error
	} else {
		err = s.db.WithContext(ctx).Where("document_id = ?", d.ID).Order("created_at DESC").First(&v).Error
	}
	if err != nil {
		return nil
	}
	dto := toVersionDTO(v)
	return &dto
}

// ListDocuments 列出知识库文档。
func (s *KnowledgeService) ListDocuments(ctx context.Context, userID, baseID string, page, pageSize int) ([]KnowledgeDocumentDTO, error) {
	if _, err := s.ensureReadableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	var rows []knowledgeentity.KnowledgeDocument
	if err := s.db.WithContext(ctx).
		Where("knowledge_base_id = ? AND deleted_time IS NULL", baseID).
		Order("updated_at DESC, id DESC").
		Limit(pageSize).Offset((page - 1) * pageSize).Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]KnowledgeDocumentDTO, 0, len(rows))
	for _, r := range rows {
		dto := toDocDTO(r)
		dto.LatestVersion = s.loadLatestVersion(ctx, r)
		out = append(out, dto)
	}
	return out, nil
}

// GetDocument 获取单个文档。
func (s *KnowledgeService) GetDocument(ctx context.Context, userID, baseID, docID string) (*KnowledgeDocumentDTO, error) {
	if _, err := s.ensureReadableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	var row knowledgeentity.KnowledgeDocument
	if err := s.db.WithContext(ctx).Where("id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", docID, baseID).First(&row).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil, common.NewDomainError(http.StatusNotFound, "knowledge_document_not_found")
		}
		return nil, err
	}
	dto := toDocDTO(row)
	dto.LatestVersion = s.loadLatestVersion(ctx, row)
	return &dto, nil
}

// ListDocumentVersions 列出文档版本历史。
func (s *KnowledgeService) ListDocumentVersions(ctx context.Context, userID, baseID, docID string) ([]KnowledgeVersionDTO, error) {
	if _, err := s.GetDocument(ctx, userID, baseID, docID); err != nil {
		return nil, err
	}
	var rows []knowledgeentity.KnowledgeDocumentVersion
	if err := s.db.WithContext(ctx).Where("document_id = ?", docID).Order("created_at DESC").Find(&rows).Error; err != nil {
		return nil, err
	}
	out := make([]KnowledgeVersionDTO, 0, len(rows))
	for _, r := range rows {
		out = append(out, toVersionDTO(r))
	}
	return out, nil
}

// DeleteDocument 软删除文档。
func (s *KnowledgeService) DeleteDocument(ctx context.Context, userID, baseID, docID string) error {
	if _, err := s.ensureManageableBase(ctx, userID, baseID); err != nil {
		return err
	}
	now := common.NowUTC()
	res := s.db.WithContext(ctx).Model(&knowledgeentity.KnowledgeDocument{}).
		Where("id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", docID, baseID).
		Updates(map[string]any{"deleted_time": now, "updated_at": now})
	if res.Error != nil {
		return res.Error
	}
	if res.RowsAffected == 0 {
		return common.NewDomainError(http.StatusNotFound, "knowledge_document_not_found")
	}
	return nil
}

type SearchResult struct {
	Hits            []KnowledgeSearchHit `json:"hits"`
	Channels        []string             `json:"channels"`
	DegradedReasons []string             `json:"degraded_reasons"`
}

func (s *KnowledgeService) GetChunk(ctx context.Context, userID, baseID, chunkID string) (*KnowledgeSearchHit, error) {
	if _, err := s.ensureReadableBase(ctx, userID, baseID); err != nil {
		return nil, err
	}
	var row struct {
		knowledgeentity.KnowledgeChunk
		Title string
	}
	err := s.db.WithContext(ctx).Table("knowledge_chunks AS c").Select("c.*, d.title").
		Joins("JOIN knowledge_documents d ON d.id = c.document_id AND d.active_version_id = c.version_id").
		Where("c.id = ? AND d.knowledge_base_id = ? AND d.deleted_time IS NULL", chunkID, baseID).Take(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, common.NewDomainError(http.StatusNotFound, "chunk_not_found")
	}
	if err != nil {
		return nil, err
	}
	return &KnowledgeSearchHit{
		ChunkID: row.ID, ChunkIDs: []string{row.ID}, DocumentID: row.DocumentID, VersionID: row.VersionID,
		KnowledgeBaseID: baseID, Title: row.Title, DocumentTitle: row.Title, Text: row.Content, Content: row.Content,
		Locators: []map[string]any{row.Locator}, Locator: row.Locator, Channels: []string{},
	}, nil
}

// Search 在单个知识库内执行向量 + 全文混合检索。
func (s *KnowledgeService) Search(ctx context.Context, userID, baseID, query string, limit int) (*SearchResult, error) {
	query = strings.TrimSpace(query)
	if query == "" || len([]rune(query)) > 4000 || limit < 1 || limit > 20 {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "search_request_invalid")
	}
	return s.searchAccessibleBases(ctx, userID, []string{baseID}, query, limit)
}

func (s *KnowledgeService) SearchAccessibleBases(ctx context.Context, userID string, kbIDs []string, query string, limit int) ([]KnowledgeSearchHit, error) {
	result, err := s.searchAccessibleBases(ctx, userID, kbIDs, query, limit)
	if err != nil {
		return nil, err
	}
	return result.Hits, nil
}

func (s *KnowledgeService) searchAccessibleBases(ctx context.Context, userID string, kbIDs []string, query string, topK int) (*SearchResult, error) {
	result := &SearchResult{Hits: []KnowledgeSearchHit{}, Channels: []string{}, DegradedReasons: []string{}}
	cleanQ := strings.TrimSpace(query)
	if cleanQ == "" {
		return result, nil
	}
	if topK < 1 || topK > 20 {
		topK = 8
	}

	var targetIDs []string
	if kbIDs == nil {
		bases, err := s.ListBases(ctx, userID)
		if err != nil {
			return nil, err
		}
		for _, b := range bases {
			targetIDs = append(targetIDs, b.ID)
		}
	} else {
		for _, id := range kbIDs {
			if _, err := s.ensureReadableBase(ctx, userID, id); err != nil {
				return nil, err
			}
			targetIDs = append(targetIDs, id)
		}
	}
	if len(targetIDs) == 0 {
		return result, nil
	}

	type rawHit struct {
		ChunkID         string         `gorm:"column:chunk_id"`
		DocumentID      string         `gorm:"column:document_id"`
		VersionID       string         `gorm:"column:version_id"`
		KnowledgeBaseID string         `gorm:"column:knowledge_base_id"`
		DocumentTitle   string         `gorm:"column:document_title"`
		Content         string         `gorm:"column:content"`
		Locator         common.JSONMap `gorm:"column:locator"`
		Score           float64        `gorm:"column:score"`
	}

	candidateLimit := topK * 2
	if s.rerank != nil {
		candidateLimit = max(candidateLimit, s.rerank.cfg.CandidateLimit)
	}
	merged := make(map[string]*KnowledgeSearchHit)
	addHit := func(h rawHit, channel string) {
		cur, exists := merged[h.ChunkID]
		if !exists {
			loc := map[string]any(h.Locator)
			if loc == nil {
				loc = map[string]any{}
			}
			merged[h.ChunkID] = &KnowledgeSearchHit{
				ChunkID:         h.ChunkID,
				ChunkIDs:        []string{h.ChunkID},
				DocumentID:      h.DocumentID,
				VersionID:       h.VersionID,
				KnowledgeBaseID: h.KnowledgeBaseID,
				Title:           h.DocumentTitle,
				DocumentTitle:   h.DocumentTitle,
				Text:            h.Content,
				Content:         h.Content,
				Locators:        []map[string]any{loc},
				Locator:         loc,
				Channels:        []string{channel},
				Score:           h.Score,
			}
		} else {
			cur.Score += h.Score
			hasCh := false
			for _, ch := range cur.Channels {
				if ch == channel {
					hasCh = true
					break
				}
			}
			if !hasCh {
				cur.Channels = append(cur.Channels, channel)
			}
		}
	}

	// 1. 语义向量召回
	if s.embedder != nil {
		vecs, err := s.embedder.EmbedTexts(ctx, []string{cleanQ})
		if err == nil && len(vecs) == 1 {
			qVec := pgvector.NewVector(vecs[0])
			var semHits []rawHit
			if err := s.db.WithContext(ctx).Raw(`
				SELECT kc.id AS chunk_id, kd.id AS document_id, kc.version_id, kd.knowledge_base_id,
				       kd.title AS document_title, kc.content, kc.locator,
				       (1.0 - (kc.embedding <=> ?)) AS score
				FROM knowledge_chunks kc
				JOIN knowledge_documents kd ON kd.id = kc.document_id AND kd.active_version_id = kc.version_id
				WHERE kd.deleted_time IS NULL
				  AND kd.knowledge_base_id IN ?
				  AND kc.embedding IS NOT NULL
				  AND (1.0 - (kc.embedding <=> ?)) >= ?
				ORDER BY kc.embedding <=> ?
				LIMIT ?
			`, qVec, targetIDs, qVec, s.semanticMinScore, qVec, candidateLimit).Scan(&semHits).Error; err == nil {
				result.Channels = append(result.Channels, "semantic")
				for i, h := range semHits {
					h.Score = 1 / float64(61+i)
					addHit(h, "semantic")
				}
			}
		}
	}

	if !slices.Contains(result.Channels, "semantic") {
		result.DegradedReasons = append(result.DegradedReasons, "semantic_unavailable")
	}

	// 2. 全文关键词召回
	tokenized := s.tokenizer.TokenizeForTSVector(cleanQ)
	if tokenized != "" {
		var kwHits []rawHit
		if err := s.db.WithContext(ctx).Raw(`
			SELECT kc.id AS chunk_id, kd.id AS document_id, kc.version_id, kd.knowledge_base_id,
			       kd.title AS document_title, kc.content, kc.locator,
			       ts_rank_cd(kc.search_document, plainto_tsquery('simple', ?)) AS score
			FROM knowledge_chunks kc
			JOIN knowledge_documents kd ON kd.id = kc.document_id AND kd.active_version_id = kc.version_id
			WHERE kd.deleted_time IS NULL
			  AND kd.knowledge_base_id IN ?
			  AND kc.search_document @@ plainto_tsquery('simple', ?)
			ORDER BY score DESC
			LIMIT ?
		`, tokenized, targetIDs, tokenized, candidateLimit).Scan(&kwHits).Error; err == nil {
			result.Channels = append(result.Channels, "fulltext")
			for i, h := range kwHits {
				h.Score = 1 / float64(61+i)
				addHit(h, "fulltext")
			}
		}
	}

	out := make([]KnowledgeSearchHit, 0, len(merged))
	for _, h := range merged {
		out = append(out, *h)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Score == out[j].Score {
			return out[i].ChunkID < out[j].ChunkID
		}
		return out[i].Score > out[j].Score
	})
	if s.rerank != nil && len(out) > 0 {
		count := min(len(out), max(topK, s.rerank.cfg.CandidateLimit))
		if ranked, err := s.rerank.rank(ctx, cleanQ, out[:count]); err == nil {
			out = ranked
			result.Channels = append(result.Channels, "rerank")
		} else {
			result.DegradedReasons = append(result.DegradedReasons, "rerank_unavailable")
		}
	}
	if len(out) > topK {
		out = out[:topK]
	}
	result.Hits = out
	return result, nil
}
