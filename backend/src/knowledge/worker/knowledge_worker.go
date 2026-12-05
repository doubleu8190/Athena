package worker

import (
	"context"
	"log"
	"strconv"
	"strings"

	"gorm.io/gorm"
	"sync"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	kbclient "athena-golang/src/knowledge/client"
	kbentity "athena-golang/src/knowledge/entity"
	kbrepository "athena-golang/src/knowledge/repository"
	kbpipe "athena-golang/src/knowledge/pipeline"
	kbservice "athena-golang/src/knowledge/service"
	"athena-golang/src/storage"
)

// KnowledgeSearchHookImpl 对应 KnowledgeSearchHookImpl.java，为内置工具提供知识库检索适配。
type KnowledgeSearchHookImpl struct {
	searchService *kbservice.KnowledgeSearchService
}

func NewKnowledgeSearchHookImpl(searchService *kbservice.KnowledgeSearchService) *KnowledgeSearchHookImpl {
	return &KnowledgeSearchHookImpl{searchService: searchService}
}

func (h *KnowledgeSearchHookImpl) Search(ctx context.Context, userID, query string, baseIDs []string, topK int) (map[string]any, error) {
	res, err := h.searchService.Search(ctx, userID, query, baseIDs, topK)
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"hits":             res.Hits,
		"channels":         res.Channels,
		"degraded_reasons": res.DegradedReasons,
	}, nil
}

// KnowledgeWorkerScheduler 对应 KnowledgeWorkerScheduler.java，异步消费 knowledge_jobs 执行解析、分块与向量化。
type KnowledgeWorkerScheduler struct {
	jobRepository       *kbrepository.KnowledgeJobRepository
	verRepository       *kbrepository.KnowledgeDocumentVersionRepository
	docRepository       *kbrepository.KnowledgeDocumentRepository
	sourceRepository    *kbrepository.KnowledgeSourceRepository
	chunkRepository     *kbrepository.KnowledgeChunkRepository
	objectStorage   *storage.ObjectStorageService
	parser          *kbpipe.DocumentParserService
	chunker         *kbpipe.TextChunker
	tokenizer       *kbpipe.ChineseTokenizer
	embeddingClient *kbclient.RemoteEmbeddingClient
	workerID        string
}

func NewKnowledgeWorkerScheduler(
	jobRepository *kbrepository.KnowledgeJobRepository,
	verRepository *kbrepository.KnowledgeDocumentVersionRepository,
	docRepository *kbrepository.KnowledgeDocumentRepository,
	sourceRepository *kbrepository.KnowledgeSourceRepository,
	chunkRepository *kbrepository.KnowledgeChunkRepository,
	objectStorage *storage.ObjectStorageService,
	parser *kbpipe.DocumentParserService,
	chunker *kbpipe.TextChunker,
	tokenizer *kbpipe.ChineseTokenizer,
	embeddingClient *kbclient.RemoteEmbeddingClient,
) *KnowledgeWorkerScheduler {
	return &KnowledgeWorkerScheduler{
		jobRepository:       jobRepository,
		verRepository:       verRepository,
		docRepository:       docRepository,
		sourceRepository:    sourceRepository,
		chunkRepository:     chunkRepository,
		objectStorage:   objectStorage,
		parser:          parser,
		chunker:         chunker,
		tokenizer:       tokenizer,
		embeddingClient: embeddingClient,
		workerID:        common.NewID("kw"),
	}
}

func (w *KnowledgeWorkerScheduler) Run(ctx context.Context, concurrency int) {
	if concurrency < 1 {
		concurrency = 2
	}
	var wg sync.WaitGroup
	for i := 0; i < concurrency; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			w.pollLoop(ctx)
		}()
	}
	wg.Wait()
}

func (w *KnowledgeWorkerScheduler) pollLoop(ctx context.Context) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			now := config.NowUTC()
			job, err := w.jobRepository.ClaimNextPending(w.workerID, now.Add(2*time.Minute), now)
			if err != nil {
				log.Printf("knowledge_worker claim err=%v", err)
				continue
			}
			if job != nil {
				w.processClaim(ctx, job)
			}
		}
	}
}

func (w *KnowledgeWorkerScheduler) processClaim(ctx context.Context, job *kbentity.KnowledgeJobEntity) {
	claimCtx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func(id string, fence int) {
		defer close(done)
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-claimCtx.Done():
				return
			case <-ticker.C:
				owned, err := w.jobRepository.RenewLease(claimCtx, id, fence, config.NowUTC().Add(2*time.Minute))
				if err != nil || !owned {
					cancel()
					return
				}
			}
		}
	}(job.ID, job.FencingToken)
	defer func() {
		cancel()
		<-done
	}()
	w.processJob(claimCtx, job)
}

func (w *KnowledgeWorkerScheduler) processJob(ctx context.Context, job *kbentity.KnowledgeJobEntity) {
	failJob := func(code string) {
		if ctx.Err() != nil {
			return
		}
		if err := w.finishJob(job, nil, code); err != nil {
			log.Printf("knowledge_worker failed to record job %s: %v", job.ID, err)
		}
	}

	ver, err := w.verRepository.SelectByID(job.TargetID)
	if err != nil || ver == nil {
		failJob("knowledge_version_not_found")
		return
	}
	doc, err := w.docRepository.SelectByID(ver.DocumentID)
	if err != nil || doc == nil {
		failJob("knowledge_document_not_found")
		return
	}

	var parts []kbpipe.Chunk
	if ver.SourceID != nil {
		src, err := w.sourceRepository.SelectByID(*ver.SourceID)
		if err != nil || src == nil {
			failJob("knowledge_source_not_found")
			return
		}
		rawBytes, err := w.objectStorage.GetBytes(ctx, src.StorageKey, 25*1024*1024)
		if err != nil {
			failJob("file_storage_unavailable")
			return
		}
		parsed, err := w.parser.ExtractChunks(src.Filename, rawBytes, w.chunker)
		if err != nil {
			failJob("document_parse_failed")
			return
		}
		parts = parsed
	} else if ver.SourceText != nil {
		parts = w.chunker.SplitSections(*ver.SourceText)
	} else {
		failJob("knowledge_source_not_found")
		return
	}

	if len(parts) == 0 {
		failJob("document_text_empty")
		return
	}
	indexTexts := make([]string, len(parts))
	for i, part := range parts {
		context := []string{strings.TrimSpace(doc.Title)}
		if part.Heading != "" {
			context = append(context, part.Heading)
		}
		if part.Sheet != "" {
			context = append(context, "Sheet: "+part.Sheet)
		}
		if part.Slide != 0 {
			context = append(context, "Slide "+strconv.Itoa(part.Slide))
		}
		indexTexts[i] = strings.TrimSpace(strings.Join(context, " | ") + "\n" + part.Content)
	}
	var vectors [][]float32
	if w.embeddingClient != nil {
		vectors, err = w.embeddingClient.EmbedBatch(ctx, indexTexts)
		if ctx.Err() != nil {
			return
		}
		if err != nil && job.Attempt < 3 {
			err = w.jobRepository.WithClaim(job, func(tx *gorm.DB) error {
				job.State = "retry"
				job.LeaseUntil = nil
				job.UpdatedAt = config.NowUTC()
				job.NextAttemptAt = job.UpdatedAt.Add(time.Duration(job.Attempt) * 5 * time.Second)
				code := "knowledge_embedding_failed"
				job.ErrorCode = &code
				return w.jobRepository.WithDB(tx).UpdateByID(job)
			})
			if err != nil {
				log.Printf("knowledge_worker failed to schedule retry %s: %v", job.ID, err)
			}
			return
		}
		if err != nil || len(vectors) != len(parts) {
			failJob("knowledge_embedding_failed")
			return
		}
	}

	chunks := make([]kbrepository.ChunkInsertRow, 0, len(parts))
	for i, part := range parts {
		var pv typehandler.PgVector
		if i < len(vectors) && len(vectors[i]) > 0 {
			pv = typehandler.NewPgVector(vectors[i])
		}
		locator := typehandler.JSONMap{"chunk_index": i + 1}
		if part.Heading != "" {
			locator["heading"] = part.Heading
		}
		if part.Sheet != "" {
			locator["sheet"] = part.Sheet
		}
		if part.Slide != 0 {
			locator["slide"] = part.Slide
		}
		if part.Page != 0 {
			locator["page"] = part.Page
		}
		chunks = append(chunks, kbrepository.ChunkInsertRow{
			Entity: kbentity.KnowledgeChunkEntity{
				ID:         common.NewID("kchk"),
				DocumentID: ver.DocumentID,
				VersionID:  ver.ID,
				Ordinal:    i + 1,
				Content:    part.Content,
				Locator:    locator,
				TokenCount: w.chunker.Count(part.Content),
				Embedding:  pv,
			},
			SearchTokens: w.tokenizer.Tokenize(indexTexts[i]),
		})
	}
	if ctx.Err() != nil {
		return
	}
	if err := w.finishJob(job, chunks, ""); err != nil {
		log.Printf("knowledge_worker failed to publish job %s: %v", job.ID, err)
		failJob("knowledge_chunk_persist_failed")
	}
}

func (w *KnowledgeWorkerScheduler) finishJob(job *kbentity.KnowledgeJobEntity, chunks []kbrepository.ChunkInsertRow, failure string) error {
	return w.jobRepository.WithClaim(job, func(tx *gorm.DB) error {
		now := config.NowUTC()
		job.UpdatedAt = now
		job.LeaseUntil = nil
		job.ErrorCode = nil
		job.State = "done"

		versions := w.verRepository.WithDB(tx)
		ver, err := versions.SelectByID(job.TargetID)
		if err != nil {
			return err
		}
		if ver == nil {
			failure = "knowledge_version_not_found"
		} else {
			documents := w.docRepository.WithDB(tx)
			doc, err := documents.LockActiveByID(ver.DocumentID)
			if err != nil {
				return err
			}
			current := doc != nil && doc.PendingVersionID != nil && *doc.PendingVersionID == ver.ID
			if !current && failure == "" {
				failure = "knowledge_version_no_longer_pending"
			}
			if current {
				ver.CompletedAt = &now
				if failure == "" {
					repository := w.chunkRepository.WithDB(tx)
					if err := repository.DeleteByVersionID(ver.ID); err != nil {
						return err
					}
					if err := repository.InsertBatch(chunks); err != nil {
						return err
					}
					ver.State = "ready"
					ver.ChunkCount = len(chunks)
					if w.embeddingClient != nil && w.embeddingClient.ProfileID() != "" {
						ver.ProfileID = w.embeddingClient.ProfileID()
					}
					doc.ActiveVersionID = &ver.ID
				} else {
					ver.State = "failed"
					ver.ErrorCode = &failure
				}
				if err := versions.UpdateByID(ver); err != nil {
					return err
				}
				doc.PendingVersionID = nil
				doc.UpdatedAt = now
				if err := documents.UpdateByID(doc); err != nil {
					return err
				}
			}
		}
		if failure != "" {
			job.State = "failed"
			job.ErrorCode = &failure
		}
		return w.jobRepository.WithDB(tx).UpdateByID(job)
	})
}
