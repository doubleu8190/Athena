package service

import (
	"context"
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"

	accmodel "athena-golang/src/access/model"
	accservice "athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	kbclient "athena-golang/src/knowledge/client"
	kbentity "athena-golang/src/knowledge/entity"
	kbrepository "athena-golang/src/knowledge/repository"
	kbmodel "athena-golang/src/knowledge/model"
	kbpipe "athena-golang/src/knowledge/pipeline"
	projrepository "athena-golang/src/project/repository"
	"athena-golang/src/storage"
	"athena-golang/src/web"

	"gorm.io/gorm"
)

// KnowledgeService 对应 KnowledgeService.java，管理知识库目录与项目绑定。
type KnowledgeService struct {
	db            *gorm.DB
	baseRepository    *kbrepository.KnowledgeBaseRepository
	projKBRepository  *kbrepository.ProjectKnowledgeBaseRepository
	projectRepository *projrepository.ProjectRepository
	accessService *accservice.AccessPolicyService
}

func NewKnowledgeService(
	db *gorm.DB,
	baseRepository *kbrepository.KnowledgeBaseRepository,
	projKBRepository *kbrepository.ProjectKnowledgeBaseRepository,
	projectRepository *projrepository.ProjectRepository,
	accessService *accservice.AccessPolicyService,
) *KnowledgeService {
	return &KnowledgeService{
		db:            db,
		baseRepository:    baseRepository,
		projKBRepository:  projKBRepository,
		projectRepository: projectRepository,
		accessService: accessService,
	}
}

func (s *KnowledgeService) CreateBase(ownerID string, req *kbmodel.KnowledgeBaseRequest) (*kbmodel.KnowledgeBaseResponse, error) {
	if req == nil || strings.TrimSpace(req.Name) == "" {
		return nil, web.ErrUnprocessable("knowledge_base_name_invalid")
	}
	scopeStr := strings.TrimSpace(req.VisibilityScope)
	if scopeStr == "" {
		scopeStr = "personal"
	}
	scope, err := accmodel.ParseVisibilityScope(scopeStr)
	if err != nil {
		return nil, web.ErrUnprocessable("visibility_scope_invalid")
	}
	deptStr := ""
	if req.OwnerDepartmentID != nil {
		deptStr = *req.OwnerDepartmentID
	}
	grantsIn, hasGrants, err := toKBGrantInputs(req.VisibilityGrants)
	if err != nil {
		return nil, err
	}
	resolvedVis, err := s.accessService.ResolveAndValidateVisibility(
		ownerID, accmodel.ResourceTypeKnowledgeBase, scope, deptStr, grantsIn, hasGrants, true, nil, false,
	)
	if err != nil {
		return nil, err
	}
	now := config.NowUTC()
	var deptPtr *string
	if resolvedVis.OwnerDepartmentID != "" {
		d := resolvedVis.OwnerDepartmentID
		deptPtr = &d
	}
	e := &kbentity.KnowledgeBaseEntity{
		ID:                common.NewID("kb"),
		OwnerID:           ownerID,
		Name:              strings.TrimSpace(req.Name),
		Description:       req.Description,
		VisibilityScope:   resolvedVis.VisibilityScope.Value(),
		OwnerDepartmentID: deptPtr,
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	if err := s.baseRepository.Insert(e); err != nil {
		return nil, err
	}
	var grants []accmodel.VisibilityGrant
	if resolvedVis.VisibilityScope == accmodel.VisibilityScopeDepartment && resolvedVis.Grants != nil {
		grants, _ = s.accessService.ReplaceResourceGrants(accmodel.ResourceTypeKnowledgeBase, e.ID, resolvedVis.Grants)
	}
	resp := kbmodel.KnowledgeBaseResponseFromEntity(e, grants)
	return &resp, nil
}

func (s *KnowledgeService) ListBases(userID string, page, pageSize int, visibilityScope, ownerDeptID string) (*kbmodel.KnowledgeBaseListResponse, error) {
	all, err := s.baseRepository.ListActive(visibilityScope, ownerDeptID)
	if err != nil {
		return nil, err
	}
	readable, err := s.filterReadableBases(userID, all)
	if err != nil {
		return nil, err
	}
	total := len(readable)
	start := min(max(0, (page-1)*pageSize), total)
	end := min(start+pageSize, total)
	pageRows := readable[start:end]
	ids := make([]string, 0, len(pageRows))
	for _, r := range pageRows {
		ids = append(ids, r.ID)
	}
	grantsMap, _ := s.accessService.ListGrantsForResources(accmodel.ResourceTypeKnowledgeBase, ids)
	items := make([]kbmodel.KnowledgeBaseResponse, 0, len(pageRows))
	for i := range pageRows {
		items = append(items, kbmodel.KnowledgeBaseResponseFromEntity(&pageRows[i], grantsMap[pageRows[i].ID]))
	}
	return &kbmodel.KnowledgeBaseListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *KnowledgeService) GetBase(userID, baseID string) (*kbmodel.KnowledgeBaseResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil {
		return nil, err
	}
	if base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireReadableOrNotFound(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeKnowledgeBase, base.ID)
	resp := kbmodel.KnowledgeBaseResponseFromEntity(base, grants)
	return &resp, nil
}

func (s *KnowledgeService) UpdateBase(userID, baseID string, req *kbmodel.KnowledgeBasePatchRequest) (*kbmodel.KnowledgeBaseResponse, error) {
	var updated kbentity.KnowledgeBaseEntity
	err := s.db.Transaction(func(tx *gorm.DB) error {
		bm := s.baseRepository.WithDB(tx)
		base, err := bm.SelectByIDForUpdate(baseID)
		if err != nil {
			return err
		}
		if base == nil {
			return web.ErrNotFound("knowledge_base_not_found")
		}
		target := base.ToAccessTarget()
		if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
			return err
		}
		if req.Name != nil {
			n := strings.TrimSpace(*req.Name)
			if n == "" {
				return web.ErrUnprocessable("knowledge_base_name_invalid")
			}
			base.Name = n
		}
		if req.Description != nil {
			base.Description = req.Description
		}
		base.UpdatedAt = config.NowUTC()
		if err := bm.UpdateByID(base); err != nil {
			return err
		}
		updated = *base
		return nil
	})
	if err != nil {
		return nil, err
	}
	grants, _ := s.accessService.ListGrants(accmodel.ResourceTypeKnowledgeBase, updated.ID)
	resp := kbmodel.KnowledgeBaseResponseFromEntity(&updated, grants)
	return &resp, nil
}

func (s *KnowledgeService) DeleteBase(userID, baseID string) error {
	err := s.db.Transaction(func(tx *gorm.DB) error {
		bm := s.baseRepository.WithDB(tx)
		base, err := bm.SelectByIDForUpdate(baseID)
		if err != nil {
			return err
		}
		if base == nil {
			return web.ErrNotFound("knowledge_base_not_found")
		}
		target := base.ToAccessTarget()
		if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
			return err
		}
		now := config.NowUTC()
		base.DeletedTime = &now
		base.UpdatedAt = now
		return bm.UpdateByID(base)
	})
	if err != nil {
		return err
	}
	return s.accessService.DeleteResourceGrants(accmodel.ResourceTypeKnowledgeBase, baseID)
}

func (s *KnowledgeService) ListProjectBases(userID, projectID string) ([]kbmodel.KnowledgeBaseResponse, error) {
	proj, err := s.projectRepository.SelectActiveByIDAndOwner(projectID, userID)
	if err != nil {
		return nil, err
	}
	if proj == nil {
		return nil, web.ErrNotFound("project_not_found")
	}
	baseIDs, err := s.projKBRepository.ListBaseIDsByProject(projectID, userID)
	if err != nil || len(baseIDs) == 0 {
		return []kbmodel.KnowledgeBaseResponse{}, err
	}
	bases, err := s.baseRepository.ListActiveByIDs(baseIDs)
	if err != nil {
		return nil, err
	}
	readable, err := s.filterReadableBases(userID, bases)
	if err != nil {
		return nil, err
	}
	ids := make([]string, 0, len(readable))
	for _, b := range readable {
		ids = append(ids, b.ID)
	}
	grantsMap, _ := s.accessService.ListGrantsForResources(accmodel.ResourceTypeKnowledgeBase, ids)
	out := make([]kbmodel.KnowledgeBaseResponse, 0, len(readable))
	for i := range readable {
		out = append(out, kbmodel.KnowledgeBaseResponseFromEntity(&readable[i], grantsMap[readable[i].ID]))
	}
	return out, nil
}

func (s *KnowledgeService) BindProjectBase(userID, projectID, baseID string) error {
	proj, err := s.projectRepository.SelectActiveByIDAndOwner(projectID, userID)
	if err != nil {
		return err
	}
	if proj == nil {
		return web.ErrNotFound("project_not_found")
	}
	if _, err := s.GetBase(userID, baseID); err != nil {
		return err
	}
	return s.projKBRepository.Upsert(&kbentity.ProjectKnowledgeBaseEntity{
		ProjectID:       projectID,
		KnowledgeBaseID: baseID,
		OwnerID:         userID,
		CreatedAt:       config.NowUTC(),
	})
}

func (s *KnowledgeService) UnbindProjectBase(userID, projectID, baseID string) error {
	proj, err := s.projectRepository.SelectActiveByIDAndOwner(projectID, userID)
	if err != nil {
		return err
	}
	if proj == nil {
		return web.ErrNotFound("project_not_found")
	}
	return s.projKBRepository.Delete(projectID, baseID, userID)
}

func (s *KnowledgeService) filterReadableBases(userID string, bases []kbentity.KnowledgeBaseEntity) ([]kbentity.KnowledgeBaseEntity, error) {
	if len(bases) == 0 {
		return nil, nil
	}
	candidates := make([]accmodel.ResourceAccessTarget, 0, len(bases))
	byID := map[string]kbentity.KnowledgeBaseEntity{}
	for i := range bases {
		candidates = append(candidates, bases[i].ToAccessTarget())
		byID[bases[i].ID] = bases[i]
	}
	readable, err := s.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeKnowledgeBase, candidates)
	if err != nil {
		return nil, err
	}
	out := make([]kbentity.KnowledgeBaseEntity, 0, len(readable))
	for _, r := range readable {
		if b, ok := byID[r.ResourceID]; ok {
			out = append(out, b)
		}
	}
	return out, nil
}

// KnowledgeDocumentService 对应 KnowledgeDocumentService.java，管理文档导入、版本、下载与删除。
type KnowledgeDocumentService struct {
	db            *gorm.DB
	baseRepository    *kbrepository.KnowledgeBaseRepository
	docRepository     *kbrepository.KnowledgeDocumentRepository
	verRepository     *kbrepository.KnowledgeDocumentVersionRepository
	sourceRepository  *kbrepository.KnowledgeSourceRepository
	jobRepository     *kbrepository.KnowledgeJobRepository
	reqRepository     *kbrepository.KnowledgeRequestRepository
	accessService *accservice.AccessPolicyService
	objectStorage *storage.ObjectStorageService
}

func NewKnowledgeDocumentService(
	db *gorm.DB,
	baseRepository *kbrepository.KnowledgeBaseRepository,
	docRepository *kbrepository.KnowledgeDocumentRepository,
	verRepository *kbrepository.KnowledgeDocumentVersionRepository,
	sourceRepository *kbrepository.KnowledgeSourceRepository,
	jobRepository *kbrepository.KnowledgeJobRepository,
	reqRepository *kbrepository.KnowledgeRequestRepository,
	accessService *accservice.AccessPolicyService,
	objectStorage *storage.ObjectStorageService,
) *KnowledgeDocumentService {
	return &KnowledgeDocumentService{
		db:            db,
		baseRepository:    baseRepository,
		docRepository:     docRepository,
		verRepository:     verRepository,
		sourceRepository:  sourceRepository,
		jobRepository:     jobRepository,
		reqRepository:     reqRepository,
		accessService: accessService,
		objectStorage: objectStorage,
	}
}

func (s *KnowledgeDocumentService) ImportText(ctx context.Context, userID, baseID, idempotencyKey string, req *kbmodel.KnowledgeTextRequest) (*kbmodel.KnowledgeImportResponse, error) {
	if req == nil {
		return nil, web.ErrUnprocessable("knowledge_document_invalid")
	}
	text := req.ResolvedText()
	if strings.TrimSpace(req.Title) == "" || strings.TrimSpace(text) == "" {
		return nil, web.ErrUnprocessable("knowledge_document_invalid")
	}
	return s.importBytes(ctx, userID, baseID, idempotencyKey, strings.TrimSpace(req.Title), strings.TrimSpace(req.Title)+".txt", "text/plain", "text", []byte(text))
}

func (s *KnowledgeDocumentService) ImportUpload(ctx context.Context, userID, baseID, idempotencyKey, filename, mimeType string, content []byte) (*kbmodel.KnowledgeImportResponse, error) {
	if len(content) == 0 {
		return nil, web.ErrUnprocessable("knowledge_document_empty")
	}
	title := strings.TrimSpace(filename)
	if title == "" {
		title = "document.txt"
	}
	return s.importBytes(ctx, userID, baseID, idempotencyKey, title, title, mimeType, "upload", content)
}

func (s *KnowledgeDocumentService) ReplaceText(ctx context.Context, userID, baseID, docID, idempotencyKey string, req *kbmodel.KnowledgeTextRequest) (*kbmodel.KnowledgeImportResponse, error) {
	text := req.ResolvedText()
	if strings.TrimSpace(text) == "" {
		return nil, web.ErrUnprocessable("knowledge_document_invalid")
	}
	return s.replaceBytes(ctx, userID, baseID, docID, idempotencyKey, "", "text/plain", "replace_text", []byte(text))
}

func (s *KnowledgeDocumentService) ReplaceUpload(ctx context.Context, userID, baseID, docID, idempotencyKey, filename, mimeType string, content []byte) (*kbmodel.KnowledgeImportResponse, error) {
	if len(content) == 0 {
		return nil, web.ErrUnprocessable("knowledge_document_empty")
	}
	return s.replaceBytes(ctx, userID, baseID, docID, idempotencyKey, filename, mimeType, "replace_upload", content)
}

func (s *KnowledgeDocumentService) replaceBytes(ctx context.Context, userID, baseID, docID, idempotencyKey, filename, mimeType, sourceType string, content []byte) (*kbmodel.KnowledgeImportResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil {
		return nil, err
	}
	if base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	doc, err := s.docRepository.SelectByIDAndBase(docID, baseID)
	if err != nil {
		return nil, err
	}
	if doc == nil {
		return nil, web.ErrNotFound("knowledge_document_not_found")
	}

	if strings.TrimSpace(filename) == "" {
		filename = doc.Title + ".txt"
	}
	if sourceType == "upload" || sourceType == "replace_upload" {
		mimeType, err = kbpipe.ValidateUpload(filename, content)
		if err != nil {
			return nil, err
		}
	}

	sha := common.SHA256HexBytes(content)
	fp := common.SHA256HexString(baseID + "\n" + docID + "\n" + sha)
	if idempotencyKey != "" {
		if ex, err := s.reqRepository.FindByIdempotency(userID, sourceType, idempotencyKey); err == nil && ex != nil {
			if ex.RequestHash != fp {
				return nil, web.ErrConflict("idempotency_conflict")
			}
			ver, _ := s.verRepository.SelectByID(ex.VersionID)
			state := "queued"
			if ver != nil {
				state = ver.State
			}
			return &kbmodel.KnowledgeImportResponse{
				DocumentID: ex.DocumentID,
				VersionID:  ex.VersionID,
				State:      state,
				StatusURL:  "/api/v1/knowledge-bases/" + baseID + "/documents/" + ex.DocumentID,
			}, nil
		}
	}

	srcID := common.NewID("ksrc")
	objKey := "knowledge/" + sha[:2] + "/" + srcID
	if err := s.objectStorage.PutBytes(ctx, objKey, content, mimeType); err != nil {
		return nil, err
	}

	now := config.NowUTC()
	verID := common.NewID("kver")
	jobID := common.NewID("kjob")
	ver := &kbentity.KnowledgeDocumentVersionEntity{
		ID:          verID,
		DocumentID:  docID,
		OwnerID:     userID,
		SourceID:    &srcID,
		ContentHash: sha,
		ProfileID:   "bge-m3",
		State:       "queued",
		Warnings:    typehandler.JSONList{},
		ChunkCount:  0,
		CreatedAt:   now,
	}
	src := &kbentity.KnowledgeSourceEntity{
		ID:         srcID,
		OwnerID:    userID,
		StorageKey: objKey,
		Filename:   filename,
		MediaType:  mimeType,
		SizeBytes:  int64(len(content)),
		SHA256:     sha,
		CreatedAt:  now,
	}
	job := &kbentity.KnowledgeJobEntity{
		ID:            jobID,
		OwnerID:       userID,
		Kind:          "index",
		TargetID:      verID,
		State:         "queued",
		Attempt:       0,
		FencingToken:  0,
		NextAttemptAt: now,
		CreatedAt:     now,
		UpdatedAt:     now,
	}

	err = s.db.Transaction(func(tx *gorm.DB) error {
		current, err := s.docRepository.WithDB(tx).LockActiveByID(docID)
		if err != nil {
			return err
		}
		if current == nil || current.KnowledgeBaseID != baseID {
			return web.ErrNotFound("knowledge_document_not_found")
		}
		if current.PendingVersionID != nil {
			return web.ErrConflict("document_update_in_progress")
		}
		current.PendingVersionID = &verID
		current.UpdatedAt = now

		if err := s.sourceRepository.WithDB(tx).Insert(src); err != nil {
			return err
		}
		if err := s.verRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		if err := s.docRepository.WithDB(tx).UpdateByID(current); err != nil {
			return err
		}
		if err := s.jobRepository.WithDB(tx).Insert(job); err != nil {
			return err
		}
		if idempotencyKey != "" {
			_ = s.reqRepository.WithDB(tx).Insert(&kbentity.KnowledgeRequestEntity{
				OwnerID:     userID,
				Operation:   sourceType,
				RequestKey:  idempotencyKey,
				RequestHash: fp,
				DocumentID:  docID,
				VersionID:   verID,
				CreatedAt:   now,
			})
		}
		return nil
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objKey)
		return nil, err
	}
	return &kbmodel.KnowledgeImportResponse{
		DocumentID: docID,
		VersionID:  verID,
		State:      "queued",
		StatusURL:  "/api/v1/knowledge-bases/" + baseID + "/documents/" + docID,
	}, nil
}

func (s *KnowledgeDocumentService) importBytes(ctx context.Context, userID, baseID, idempotencyKey, title, filename, mimeType, sourceType string, content []byte) (*kbmodel.KnowledgeImportResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil {
		return nil, err
	}
	if base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}

	if sourceType == "upload" || sourceType == "replace_upload" {
		mimeType, err = kbpipe.ValidateUpload(filename, content)
		if err != nil {
			return nil, err
		}
	}

	sha := common.SHA256HexBytes(content)
	fp := common.SHA256HexString(baseID + "\n" + title + "\n" + sha)
	if idempotencyKey != "" {
		if ex, err := s.reqRepository.FindByIdempotency(userID, sourceType, idempotencyKey); err == nil && ex != nil {
			if ex.RequestHash != fp {
				return nil, web.ErrConflict("idempotency_conflict")
			}
			ver, _ := s.verRepository.SelectByID(ex.VersionID)
			state := "queued"
			if ver != nil {
				state = ver.State
			}
			return &kbmodel.KnowledgeImportResponse{
				DocumentID: ex.DocumentID,
				VersionID:  ex.VersionID,
				State:      state,
				StatusURL:  "/api/v1/knowledge-bases/" + baseID + "/documents/" + ex.DocumentID,
			}, nil
		}
	}

	srcID := common.NewID("ksrc")
	objKey := "knowledge/" + sha[:2] + "/" + srcID
	if err := s.objectStorage.PutBytes(ctx, objKey, content, mimeType); err != nil {
		return nil, err
	}

	now := config.NowUTC()
	docID := common.NewID("kdoc")
	verID := common.NewID("kver")
	jobID := common.NewID("kjob")
	doc := &kbentity.KnowledgeDocumentEntity{
		ID:               docID,
		OwnerID:          userID,
		KnowledgeBaseID:  baseID,
		Title:            title,
		PendingVersionID: &verID,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	ver := &kbentity.KnowledgeDocumentVersionEntity{
		ID:          verID,
		DocumentID:  docID,
		OwnerID:     userID,
		SourceID:    &srcID,
		ContentHash: sha,
		ProfileID:   "bge-m3",
		State:       "queued",
		Warnings:    typehandler.JSONList{},
		ChunkCount:  0,
		CreatedAt:   now,
	}
	src := &kbentity.KnowledgeSourceEntity{
		ID:         srcID,
		OwnerID:    userID,
		StorageKey: objKey,
		Filename:   filename,
		MediaType:  mimeType,
		SizeBytes:  int64(len(content)),
		SHA256:     sha,
		CreatedAt:  now,
	}
	job := &kbentity.KnowledgeJobEntity{
		ID:            jobID,
		OwnerID:       userID,
		Kind:          "index",
		TargetID:      verID,
		State:         "queued",
		Attempt:       0,
		FencingToken:  0,
		NextAttemptAt: now,
		CreatedAt:     now,
		UpdatedAt:     now,
	}

	err = s.db.Transaction(func(tx *gorm.DB) error {
		if err := s.sourceRepository.WithDB(tx).Insert(src); err != nil {
			return err
		}
		if err := s.docRepository.WithDB(tx).Insert(doc); err != nil {
			return err
		}
		if err := s.verRepository.WithDB(tx).Insert(ver); err != nil {
			return err
		}
		if err := s.jobRepository.WithDB(tx).Insert(job); err != nil {
			return err
		}
		if idempotencyKey != "" {
			_ = s.reqRepository.WithDB(tx).Insert(&kbentity.KnowledgeRequestEntity{
				OwnerID:     userID,
				Operation:   sourceType,
				RequestKey:  idempotencyKey,
				RequestHash: fp,
				DocumentID:  docID,
				VersionID:   verID,
				CreatedAt:   now,
			})
		}
		return nil
	})
	if err != nil {
		_ = s.objectStorage.Delete(ctx, objKey)
		return nil, err
	}
	return &kbmodel.KnowledgeImportResponse{
		DocumentID: docID,
		VersionID:  verID,
		State:      "queued",
		StatusURL:  "/api/v1/knowledge-bases/" + baseID + "/documents/" + docID,
	}, nil
}

func (s *KnowledgeDocumentService) ListDocuments(userID, baseID string, page, pageSize int) (*kbmodel.KnowledgeDocumentListResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil {
		return nil, err
	}
	if base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireReadableOrNotFound(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	rows, total, err := s.docRepository.ListByBasePaged(baseID, page, pageSize)
	if err != nil {
		return nil, err
	}
	verIDs := make([]string, 0, len(rows))
	for _, r := range rows {
		if r.PendingVersionID != nil {
			verIDs = append(verIDs, *r.PendingVersionID)
		} else if r.ActiveVersionID != nil {
			verIDs = append(verIDs, *r.ActiveVersionID)
		}
	}
	verMap, _ := s.verRepository.SelectByIDs(verIDs)
	items := make([]kbmodel.KnowledgeDocumentResponse, 0, len(rows))
	for i := range rows {
		var latest *kbentity.KnowledgeDocumentVersionEntity
		if rows[i].PendingVersionID != nil {
			if v, ok := verMap[*rows[i].PendingVersionID]; ok {
				latest = &v
			}
		} else if rows[i].ActiveVersionID != nil {
			if v, ok := verMap[*rows[i].ActiveVersionID]; ok {
				latest = &v
			}
		}
		items = append(items, kbmodel.KnowledgeDocumentResponseFromEntity(&rows[i], latest))
	}
	return &kbmodel.KnowledgeDocumentListResponse{Items: items, Total: total, Page: page, PageSize: pageSize}, nil
}

func (s *KnowledgeDocumentService) GetDocument(userID, baseID, docID string) (*kbmodel.KnowledgeDocumentResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil || base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireReadableOrNotFound(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	doc, err := s.docRepository.SelectByIDAndBase(docID, baseID)
	if err != nil {
		return nil, err
	}
	if doc == nil {
		return nil, web.ErrNotFound("knowledge_document_not_found")
	}
	var latest *kbentity.KnowledgeDocumentVersionEntity
	if doc.PendingVersionID != nil {
		latest, _ = s.verRepository.SelectByID(*doc.PendingVersionID)
	} else if doc.ActiveVersionID != nil {
		latest, _ = s.verRepository.SelectByID(*doc.ActiveVersionID)
	}
	resp := kbmodel.KnowledgeDocumentResponseFromEntity(doc, latest)
	return &resp, nil
}

func (s *KnowledgeDocumentService) DeleteDocument(userID, baseID, docID string) error {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil || base == nil {
		return web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
		return err
	}
	doc, err := s.docRepository.SelectByIDAndBase(docID, baseID)
	if err != nil {
		return err
	}
	if doc == nil {
		return web.ErrNotFound("knowledge_document_not_found")
	}
	now := config.NowUTC()
	doc.DeletedTime = &now
	doc.UpdatedAt = now
	return s.docRepository.UpdateByID(doc)
}

func (s *KnowledgeDocumentService) OpenSourceDownload(ctx context.Context, userID, baseID, docID string) (string, string, io.ReadCloser, error) {
	doc, err := s.GetDocument(userID, baseID, docID)
	if err != nil {
		return "", "", nil, err
	}
	verID := doc.ActiveVersionID
	if verID == nil {
		verID = doc.PendingVersionID
	}
	if verID == nil {
		return "", "", nil, web.ErrNotFound("knowledge_version_not_found")
	}
	ver, err := s.verRepository.SelectByID(*verID)
	if err != nil || ver == nil || ver.SourceID == nil {
		return "", "", nil, web.ErrNotFound("knowledge_version_not_found")
	}
	src, err := s.sourceRepository.SelectByID(*ver.SourceID)
	if err != nil || src == nil {
		return "", "", nil, web.ErrNotFound("knowledge_source_not_found")
	}
	rc, err := s.objectStorage.GetStream(ctx, src.StorageKey)
	if err != nil {
		return "", "", nil, err
	}
	return src.Filename, src.MediaType, rc, nil
}

func (s *KnowledgeDocumentService) ListVersions(userID, baseID, docID string) ([]kbmodel.KnowledgeVersionResponse, error) {
	if _, err := s.GetDocument(userID, baseID, docID); err != nil {
		return nil, err
	}
	rows, err := s.verRepository.ListByDocumentID(docID)
	if err != nil {
		return nil, err
	}
	items := make([]kbmodel.KnowledgeVersionResponse, 0, len(rows))
	for i := range rows {
		items = append(items, kbmodel.KnowledgeVersionResponseFromEntity(&rows[i]))
	}
	return items, nil
}

func (s *KnowledgeDocumentService) RetryVersion(userID, baseID, docID, versionID string) (*kbmodel.KnowledgeVersionResponse, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil || base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	var ver *kbentity.KnowledgeDocumentVersionEntity
	err = s.db.Transaction(func(tx *gorm.DB) error {
		doc, err := s.docRepository.WithDB(tx).LockActiveByID(docID)
		if err != nil {
			return err
		}
		if doc == nil || doc.KnowledgeBaseID != baseID {
			return web.ErrNotFound("knowledge_document_not_found")
		}
		if doc.PendingVersionID != nil {
			return web.ErrConflict("document_update_in_progress")
		}
		ver, err = s.verRepository.WithDB(tx).SelectByID(versionID)
		if err != nil {
			return err
		}
		if ver == nil || ver.DocumentID != docID {
			return web.ErrNotFound("knowledge_version_not_found")
		}
		if ver.State != "failed" {
			return web.ErrConflict("knowledge_version_not_retryable")
		}

		now := config.NowUTC()
		ver.State = "queued"
		ver.ErrorCode = nil
		ver.CompletedAt = nil
		ver.Warnings = typehandler.JSONList{}
		ver.ChunkCount = 0

		doc.PendingVersionID = &ver.ID
		doc.UpdatedAt = now

		job := &kbentity.KnowledgeJobEntity{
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

		if err := s.verRepository.WithDB(tx).UpdateByID(ver); err != nil {
			return err
		}
		if err := s.docRepository.WithDB(tx).UpdateByID(doc); err != nil {
			return err
		}
		return s.jobRepository.WithDB(tx).Insert(job)
	})
	if err != nil {
		return nil, err
	}
	resp := kbmodel.KnowledgeVersionResponseFromEntity(ver)
	return &resp, nil
}

func (s *KnowledgeDocumentService) RenameDocument(userID, baseID, docID, title string) (*kbmodel.KnowledgeDocumentResponse, error) {
	trimmed := strings.TrimSpace(title)
	if trimmed == "" || len([]rune(trimmed)) > 255 {
		return nil, web.ErrUnprocessable("knowledge_document_invalid")
	}
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil || base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireManageable(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	doc, err := s.docRepository.SelectByIDAndBase(docID, baseID)
	if err != nil {
		return nil, err
	}
	if doc == nil {
		return nil, web.ErrNotFound("knowledge_document_not_found")
	}
	doc.Title = trimmed
	doc.UpdatedAt = config.NowUTC()
	if err := s.docRepository.UpdateByID(doc); err != nil {
		return nil, err
	}
	return s.GetDocument(userID, baseID, docID)
}

func (s *KnowledgeDocumentService) OpenVersionSourceDownload(ctx context.Context, userID, baseID, docID, versionID string) (string, string, io.ReadCloser, error) {
	if _, err := s.GetDocument(userID, baseID, docID); err != nil {
		return "", "", nil, err
	}
	ver, err := s.verRepository.SelectByID(versionID)
	if err != nil || ver == nil || ver.DocumentID != docID || ver.SourceID == nil {
		return "", "", nil, web.ErrNotFound("knowledge_version_not_found")
	}
	src, err := s.sourceRepository.SelectByID(*ver.SourceID)
	if err != nil || src == nil {
		return "", "", nil, web.ErrNotFound("knowledge_source_not_found")
	}
	rc, err := s.objectStorage.GetStream(ctx, src.StorageKey)
	if err != nil {
		return "", "", nil, err
	}
	return src.Filename, src.MediaType, rc, nil
}

// KnowledgeSearchService 对应 KnowledgeSearchService.java，执行向量+全文 RRF 混合检索及可选远程重排。
type KnowledgeSearchService struct {
	baseRepository       *kbrepository.KnowledgeBaseRepository
	chunkRepository      *kbrepository.KnowledgeChunkRepository
	accessService    *accservice.AccessPolicyService
	embeddingClient  *kbclient.RemoteEmbeddingClient
	rerankClient     *kbclient.RemoteRerankClient
	tokenizer        *kbpipe.ChineseTokenizer
	semanticMinScore float64
	rerankProps      config.RerankProperties
}

func NewKnowledgeSearchService(
	baseRepository *kbrepository.KnowledgeBaseRepository,
	chunkRepository *kbrepository.KnowledgeChunkRepository,
	accessService *accservice.AccessPolicyService,
	embeddingClient *kbclient.RemoteEmbeddingClient,
	rerankClient *kbclient.RemoteRerankClient,
	tokenizer *kbpipe.ChineseTokenizer,
	semanticMinScore float64,
	rerankProps config.RerankProperties,
) *KnowledgeSearchService {
	return &KnowledgeSearchService{
		baseRepository:       baseRepository,
		chunkRepository:      chunkRepository,
		accessService:    accessService,
		embeddingClient:  embeddingClient,
		rerankClient:     rerankClient,
		tokenizer:        tokenizer,
		semanticMinScore: semanticMinScore,
		rerankProps:      rerankProps,
	}
}

func (s *KnowledgeSearchService) Search(ctx context.Context, userID, query string, requestedBaseIDs []string, topK int) (*kbmodel.KnowledgeSearchResponse, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return nil, web.ErrUnprocessable("knowledge_search_query_invalid")
	}
	if topK <= 0 {
		topK = 8
	}
	if topK > 50 {
		topK = 50
	}

	// 严格区分 nil（未显式指定 -> 默认检索公司/本部门可读库）与非 nil 空切片 []（显式关闭知识库检索）
	if requestedBaseIDs != nil && len(requestedBaseIDs) == 0 {
		return &kbmodel.KnowledgeSearchResponse{
			Hits:            []kbmodel.KnowledgeSearchHit{},
			Channels:        []string{},
			DegradedReasons: []string{},
		}, nil
	}

	var candidateBases []kbentity.KnowledgeBaseEntity
	var err error
	if len(requestedBaseIDs) > 0 {
		candidateBases, err = s.baseRepository.ListActiveByIDs(requestedBaseIDs)
	} else {
		candidateBases, err = s.baseRepository.ListActive("", "")
	}
	if err != nil {
		return nil, err
	}
	if len(candidateBases) == 0 {
		return &kbmodel.KnowledgeSearchResponse{
			Hits:            []kbmodel.KnowledgeSearchHit{},
			Channels:        []string{},
			DegradedReasons: []string{},
		}, nil
	}
	targets := make([]accmodel.ResourceAccessTarget, 0, len(candidateBases))
	for i := range candidateBases {
		targets = append(targets, candidateBases[i].ToAccessTarget())
	}
	readable, err := s.accessService.FilterReadableTargets(userID, accmodel.ResourceTypeKnowledgeBase, targets)
	if err != nil || len(readable) == 0 {
		return &kbmodel.KnowledgeSearchResponse{
			Hits:            []kbmodel.KnowledgeSearchHit{},
			Channels:        []string{},
			DegradedReasons: []string{},
		}, err
	}
	allowedBaseIDs := make([]string, 0, len(readable))
	for _, r := range readable {
		allowedBaseIDs = append(allowedBaseIDs, r.ResourceID)
	}

	candLimit := max(topK*3, s.rerankProps.CandidateLimit)
	if candLimit <= 0 {
		candLimit = 32
	}

	tsQuery := s.tokenizer.Keywords(q)
	ftRows, _ := s.chunkRepository.SearchFullText(allowedBaseIDs, tsQuery, candLimit)

	var vecRows []kbrepository.ScoredChunkRow
	if s.embeddingClient != nil {
		if vecs, err := s.embeddingClient.EmbedBatch(ctx, []string{q}); err == nil && len(vecs) == 1 && len(vecs[0]) > 0 {
			lit := formatVectorLiteral(vecs[0])
			rawVec, _ := s.chunkRepository.SearchVector(allowedBaseIDs, lit, s.embeddingClient.ProfileID(), candLimit)
			for _, row := range rawVec {
				if row.Score >= s.semanticMinScore {
					vecRows = append(vecRows, row)
				}
			}
		}
	}

	// RRF 融合排序
	type fused struct {
		row   kbrepository.ScoredChunkRow
		score float64
	}
	const rrfK = 60.0
	fusedMap := map[string]*fused{}
	for rank, r := range vecRows {
		entry := fusedMap[r.ChunkID]
		if entry == nil {
			entry = &fused{row: r}
			fusedMap[r.ChunkID] = entry
		}
		entry.score += 1.0 / (rrfK + float64(rank+1))
	}
	for rank, r := range ftRows {
		entry := fusedMap[r.ChunkID]
		if entry == nil {
			entry = &fused{row: r}
			fusedMap[r.ChunkID] = entry
		}
		entry.score += 1.0 / (rrfK + float64(rank+1))
	}
	fusedList := make([]*fused, 0, len(fusedMap))
	for _, item := range fusedMap {
		fusedList = append(fusedList, item)
	}
	sort.Slice(fusedList, func(i, j int) bool { return fusedList[i].score > fusedList[j].score })

	channels := []string{}
	if len(vecRows) > 0 {
		channels = append(channels, "vector")
	}
	if len(ftRows) > 0 {
		channels = append(channels, "fts")
	}

	if s.rerankClient != nil && len(fusedList) > 0 {
		docs := make([]string, 0, len(fusedList))
		for _, f := range fusedList {
			docs = append(docs, f.row.Content)
		}
		if reranked, err := s.rerankClient.Rerank(ctx, q, docs, topK); err == nil && len(reranked) > 0 {
			hits := make([]kbmodel.KnowledgeSearchHit, 0, len(reranked))
			for _, rr := range reranked {
				if rr.Index < 0 || rr.Index >= len(fusedList) {
					continue
				}
				if s.rerankProps.MinScore != nil && rr.RelevanceScore < *s.rerankProps.MinScore {
					continue
				}
				r := fusedList[rr.Index].row
				hits = append(hits, kbmodel.KnowledgeSearchHit{
					ChunkID:         r.ChunkID,
					ChunkIDs:        []string{r.ChunkID},
					KnowledgeBaseID: r.KnowledgeBaseID,
					DocumentID:      r.DocumentID,
					VersionID:       r.VersionID,
					Title:           r.DocumentTitle,
					Text:            r.Content,
					Locators:        searchLocators(r),
					Channels:        channels,
					ChunkIndex:      r.ChunkIndex,
					Score:           rr.RelevanceScore,
				})
			}
			return &kbmodel.KnowledgeSearchResponse{
				Hits:            hits,
				Channels:        append(channels, "rerank"),
				DegradedReasons: []string{},
			}, nil
		}
	}

	if len(fusedList) > topK {
		fusedList = fusedList[:topK]
	}
	hits := make([]kbmodel.KnowledgeSearchHit, 0, len(fusedList))
	for _, f := range fusedList {
		r := f.row
		hits = append(hits, kbmodel.KnowledgeSearchHit{
			ChunkID:         r.ChunkID,
			ChunkIDs:        []string{r.ChunkID},
			KnowledgeBaseID: r.KnowledgeBaseID,
			DocumentID:      r.DocumentID,
			VersionID:       r.VersionID,
			Title:           r.DocumentTitle,
			Text:            r.Content,
			Locators:        searchLocators(r),
			Channels:        channels,
			ChunkIndex:      r.ChunkIndex,
			Score:           f.score,
		})
	}
	return &kbmodel.KnowledgeSearchResponse{
		Hits:            hits,
		Channels:        channels,
		DegradedReasons: []string{},
	}, nil
}

func searchLocators(row kbrepository.ScoredChunkRow) []map[string]any {
	locator := map[string]any{"chunk_index": row.ChunkIndex}
	for key, value := range row.Locator {
		if key != "chunk_index" {
			locator[key] = value
		}
	}
	return []map[string]any{locator}
}

func (s *KnowledgeSearchService) GetChunk(userID, baseID, chunkID string) (*kbmodel.KnowledgeSearchHit, error) {
	base, err := s.baseRepository.SelectByID(baseID)
	if err != nil {
		return nil, err
	}
	if base == nil {
		return nil, web.ErrNotFound("knowledge_base_not_found")
	}
	target := base.ToAccessTarget()
	if err := s.accessService.RequireReadableOrNotFound(userID, &target, "knowledge_base_not_found"); err != nil {
		return nil, err
	}
	row, err := s.chunkRepository.SelectByIDAndBase(chunkID, baseID)
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, web.ErrNotFound("knowledge_chunk_not_found")
	}
	return &kbmodel.KnowledgeSearchHit{
		ChunkID:         row.ChunkID,
		ChunkIDs:        []string{row.ChunkID},
		KnowledgeBaseID: row.KnowledgeBaseID,
		DocumentID:      row.DocumentID,
		VersionID:       row.VersionID,
		Title:           row.DocumentTitle,
		Text:            row.Content,
		Locators:        searchLocators(*row),
		Channels:        []string{},
		ChunkIndex:      row.ChunkIndex,
		Score:           1.0,
	}, nil
}

func formatVectorLiteral(vec []float32) string {
	var sb strings.Builder
	sb.WriteByte('[')
	for i, v := range vec {
		if i > 0 {
			sb.WriteByte(',')
		}
		sb.WriteString(strconv.FormatFloat(float64(v), 'f', -1, 32))
	}
	sb.WriteByte(']')
	return sb.String()
}

func toKBGrantInputs(dtos []kbmodel.VisibilityGrantDTO) ([]accmodel.VisibilityGrantInput, bool, error) {
	if dtos == nil {
		return nil, false, nil
	}
	out := make([]accmodel.VisibilityGrantInput, 0, len(dtos))
	for _, d := range dtos {
		tt, err := accmodel.ParseGrantTargetType(d.TargetType)
		if err != nil {
			return nil, true, web.ErrUnprocessable("visibility_grant_invalid")
		}
		out = append(out, accmodel.VisibilityGrantInput{
			TargetType:            tt,
			TargetID:              d.TargetID,
			IncludeSubdepartments: d.IncludeSubdepartments,
		})
	}
	return out, true, nil
}

var _ = fmt.Sprintf
