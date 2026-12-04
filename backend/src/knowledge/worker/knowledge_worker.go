package worker

import (
	knowledgeentity "athena-golang/src/knowledge/entity"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"sync"
	"time"

	"github.com/pgvector/pgvector-go"
	"gorm.io/gorm"

	"athena-golang/src/common"
	"athena-golang/src/knowledge/client"
	"athena-golang/src/knowledge/pipeline"
	"athena-golang/src/storage"
)

const maxKnowledgeJobAttempts = 3

// KnowledgeWorker 知识库异步文档解析与向量索引消费者。
type KnowledgeWorker struct {
	db               *gorm.DB
	store            *storage.Client
	extractor        *parser.DocumentExtractor
	tokenizer        *parser.ChineseTokenizer
	embedder         *embedding.Client
	ownerConcurrency int
}

// NewKnowledgeWorker 创建知识库异步 Worker。
func NewKnowledgeWorker(
	db *gorm.DB,
	store *storage.Client,
	extractor *parser.DocumentExtractor,
	tokenizer *parser.ChineseTokenizer,
	embedder *embedding.Client,
	ownerConcurrency int,
) *KnowledgeWorker {
	if extractor == nil {
		extractor = parser.NewDocumentExtractor(nil)
	}
	if tokenizer == nil {
		tokenizer = parser.NewChineseTokenizer()
	}
	if ownerConcurrency < 1 {
		ownerConcurrency = 2
	}
	return &KnowledgeWorker{
		db:               db,
		store:            store,
		extractor:        extractor,
		tokenizer:        tokenizer,
		embedder:         embedder,
		ownerConcurrency: ownerConcurrency,
	}
}

// Run 启动 concurrency 个消费协程直至 ctx 取消。
func (w *KnowledgeWorker) Run(ctx context.Context, concurrency int) {
	if concurrency < 1 {
		concurrency = 2
	}
	var wg sync.WaitGroup
	for i := 0; i < concurrency; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			for {
				if ctx.Err() != nil {
					return
				}
				claimed, err := w.RunOnce(ctx)
				if err != nil {
					log.Printf("knowledge-worker[%d] error: %v", idx, err)
					select {
					case <-ctx.Done():
						return
					case <-time.After(2 * time.Second):
					}
					continue
				}
				if !claimed {
					select {
					case <-ctx.Done():
						return
					case <-time.After(1 * time.Second):
					}
				}
			}
		}(i)
	}
	wg.Wait()
}

// RunOnce 尝试抢占并执行一个待处理的知识库作业。
func (w *KnowledgeWorker) RunOnce(ctx context.Context) (bool, error) {
	now := common.NowUTC()
	leaseUntil := now.Add(5 * time.Minute)
	var job knowledgeentity.KnowledgeJob

	err := w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		err := tx.Raw(`
			SELECT * FROM knowledge_jobs
			WHERE state IN ('queued', 'retry')
			  AND next_attempt_at <= ?
			  AND (
			    SELECT COUNT(*) FROM knowledge_jobs r
			    WHERE r.owner_id = knowledge_jobs.owner_id
			      AND r.state = 'processing'
			      AND (r.lease_until IS NULL OR r.lease_until > ?)
			  ) < ?
			ORDER BY next_attempt_at ASC, created_at ASC
			FOR UPDATE SKIP LOCKED
			LIMIT 1
		`, now, now, w.ownerConcurrency).Scan(&job).Error
		if err != nil {
			return err
		}
		if job.ID == "" {
			return gorm.ErrRecordNotFound
		}
		return tx.Model(&knowledgeentity.KnowledgeJob{}).Where("id = ?", job.ID).Updates(map[string]any{
			"state":         "processing",
			"attempt":       job.Attempt + 1,
			"fencing_token": job.FencingToken + 1,
			"lease_until":   leaseUntil,
			"updated_at":    now,
		}).Error
	})
	if err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return false, nil
		}
		return false, err
	}

	job.Attempt++
	job.FencingToken++
	if err := w.processJob(ctx, job); err != nil {
		w.failOrRetry(ctx, job, err)
	}
	return true, nil
}

func (w *KnowledgeWorker) processJob(ctx context.Context, job knowledgeentity.KnowledgeJob) error {
	if job.Kind != "index" {
		return w.db.WithContext(ctx).Model(&knowledgeentity.KnowledgeJob{}).Where("id = ? AND fencing_token = ?", job.ID, job.FencingToken).
			Updates(map[string]any{"state": "done", "updated_at": common.NowUTC()}).Error
	}

	var ver knowledgeentity.KnowledgeDocumentVersion
	if err := w.db.WithContext(ctx).First(&ver, "id = ?", job.TargetID).Error; err != nil {
		return err
	}

	var rawText string
	var warnings []string
	if ver.SourceText != nil && *ver.SourceText != "" {
		rawText = *ver.SourceText
	} else if ver.SourceID != nil {
		if w.store == nil {
			return errors.New("knowledge_storage_unavailable")
		}
		var src knowledgeentity.KnowledgeSource
		if err := w.db.WithContext(ctx).First(&src, "id = ?", *ver.SourceID).Error; err != nil {
			return err
		}
		rc, _, err := w.store.GetObject(ctx, src.StorageKey)
		if err != nil {
			return err
		}
		data, err := io.ReadAll(io.LimitReader(rc, 25*1024*1024))
		_ = rc.Close()
		if err != nil {
			return err
		}
		extracted, err := w.extractor.Extract(ctx, src.Filename, src.MediaType, data)
		if err != nil {
			return err
		}
		rawText = extracted.Text
		warnings = extracted.Warnings
	}

	chunks := parser.ChunkText(rawText, 400, 80)
	var vectors [][]float32
	if w.embedder != nil && len(chunks) > 0 {
		texts := make([]string, len(chunks))
		for i, ch := range chunks {
			texts[i] = ch.Content
		}
		var err error
		vectors, err = w.embedder.EmbedTexts(ctx, texts)
		if err != nil {
			// Embedding 服务不可用时降级为纯全文索引，确保文档仍可进入 ready
			log.Printf("knowledge-worker embedding degraded job=%s err=%v", job.ID, err)
			warnings = append(warnings, "embedding_degraded_fulltext_only")
			vectors = nil
		}
	}

	warnJSON, _ := json.Marshal(warnings)
	if len(warnJSON) == 0 {
		warnJSON = []byte("[]")
	}
	now := common.NowUTC()

	return w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var curJob knowledgeentity.KnowledgeJob
		if err := tx.First(&curJob, "id = ? AND fencing_token = ?", job.ID, job.FencingToken).Error; err != nil {
			return err
		}
		if err := tx.Where("version_id = ?", ver.ID).Delete(&knowledgeentity.KnowledgeChunk{}).Error; err != nil {
			return err
		}
		for i, ch := range chunks {
			tokenized := w.tokenizer.TokenizeForTSVector(ch.Content)
			locBytes, _ := json.Marshal(ch.Locator)
			var vecArg any
			if i < len(vectors) && len(vectors[i]) > 0 {
				vecArg = pgvector.NewVector(vectors[i])
			}
			chunkID := common.NewID("kchk")
			if err := tx.Exec(`
				INSERT INTO knowledge_chunks (id, document_id, version_id, ordinal, content, locator, token_count, search_document, embedding)
				VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, to_tsvector('simple', ?), ?)
			`, chunkID, ver.DocumentID, ver.ID, ch.Ordinal, ch.Content, string(locBytes), ch.TokenCount, tokenized, vecArg).Error; err != nil {
				return err
			}
		}

		if err := tx.Model(&knowledgeentity.KnowledgeDocumentVersion{}).Where("id = ?", ver.ID).Updates(map[string]any{
			"state":        "ready",
			"warnings":     common.JSONRaw(warnJSON),
			"chunk_count":  len(chunks),
			"completed_at": now,
		}).Error; err != nil {
			return err
		}
		if err := tx.Model(&knowledgeentity.KnowledgeDocument{}).Where("id = ?", ver.DocumentID).Updates(map[string]any{
			"active_version_id":  ver.ID,
			"pending_version_id": nil,
			"updated_at":         now,
		}).Error; err != nil {
			return err
		}
		return tx.Model(&curJob).Updates(map[string]any{
			"state":      "done",
			"updated_at": now,
		}).Error
	})
}

func (w *KnowledgeWorker) failOrRetry(ctx context.Context, job knowledgeentity.KnowledgeJob, cause error) {
	now := common.NowUTC()
	errCode := common.FormatErrorCode(cause, "knowledge_index_failed")
	if len(errCode) > 64 {
		errCode = errCode[:64]
	}

	if job.Attempt < maxKnowledgeJobAttempts {
		nextAt := now.Add(time.Duration(job.Attempt*10) * time.Second)
		_ = w.db.WithContext(ctx).Model(&knowledgeentity.KnowledgeJob{}).
			Where("id = ? AND fencing_token = ?", job.ID, job.FencingToken).
			Updates(map[string]any{
				"state":           "retry",
				"next_attempt_at": nextAt,
				"error_code":      errCode,
				"updated_at":      now,
			}).Error
		return
	}

	_ = w.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		_ = tx.Model(&knowledgeentity.KnowledgeJob{}).
			Where("id = ? AND fencing_token = ?", job.ID, job.FencingToken).
			Updates(map[string]any{
				"state":      "failed",
				"error_code": errCode,
				"updated_at": now,
			}).Error
		return tx.Model(&knowledgeentity.KnowledgeDocumentVersion{}).
			Where("id = ?", job.TargetID).
			Updates(map[string]any{
				"state":        "failed",
				"error_code":   errCode,
				"completed_at": now,
			}).Error
	})
}
