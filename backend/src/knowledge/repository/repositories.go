package repository

import (
	"context"
	"errors"
	"time"

	"athena-golang/src/config/typehandler"
	"athena-golang/src/knowledge/entity"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type KnowledgeBaseRepository struct{ db *gorm.DB }

func NewKnowledgeBaseRepository(db *gorm.DB) *KnowledgeBaseRepository { return &KnowledgeBaseRepository{db: db} }
func (m *KnowledgeBaseRepository) WithDB(tx *gorm.DB) *KnowledgeBaseRepository {
	return &KnowledgeBaseRepository{db: tx}
}
func (m *KnowledgeBaseRepository) Insert(e *entity.KnowledgeBaseEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeBaseRepository) UpdateByID(e *entity.KnowledgeBaseEntity) error {
	return m.db.Save(e).Error
}
func (m *KnowledgeBaseRepository) SelectByID(id string) (*entity.KnowledgeBaseEntity, error) {
	var row entity.KnowledgeBaseEntity
	err := m.db.Where("id = ? AND deleted_time IS NULL", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
func (m *KnowledgeBaseRepository) SelectByIDForUpdate(id string) (*entity.KnowledgeBaseEntity, error) {
	var row entity.KnowledgeBaseEntity
	err := m.db.Clauses(clause.Locking{Strength: "UPDATE"}).Where("id = ? AND deleted_time IS NULL", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
func (m *KnowledgeBaseRepository) ListActive(visibilityScope, ownerDeptID string) ([]entity.KnowledgeBaseEntity, error) {
	q := m.db.Where("deleted_time IS NULL")
	if visibilityScope != "" {
		q = q.Where("visibility_scope = ?", visibilityScope)
	}
	if ownerDeptID != "" {
		q = q.Where("owner_department_id = ?", ownerDeptID)
	}
	var rows []entity.KnowledgeBaseEntity
	err := q.Order("updated_at DESC, id DESC").Find(&rows).Error
	return rows, err
}
func (m *KnowledgeBaseRepository) ListActiveByIDs(ids []string) ([]entity.KnowledgeBaseEntity, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	var rows []entity.KnowledgeBaseEntity
	err := m.db.Where("id IN ? AND deleted_time IS NULL", ids).Find(&rows).Error
	return rows, err
}

type KnowledgeDocumentRepository struct{ db *gorm.DB }

func NewKnowledgeDocumentRepository(db *gorm.DB) *KnowledgeDocumentRepository {
	return &KnowledgeDocumentRepository{db: db}
}
func (m *KnowledgeDocumentRepository) WithDB(tx *gorm.DB) *KnowledgeDocumentRepository {
	return &KnowledgeDocumentRepository{db: tx}
}
func (m *KnowledgeDocumentRepository) Insert(e *entity.KnowledgeDocumentEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeDocumentRepository) UpdateByID(e *entity.KnowledgeDocumentEntity) error {
	return m.db.Save(e).Error
}
func (m *KnowledgeDocumentRepository) SelectByIDAndBase(docID, baseID string) (*entity.KnowledgeDocumentEntity, error) {
	var row entity.KnowledgeDocumentEntity
	err := m.db.Where("id = ? AND knowledge_base_id = ? AND deleted_time IS NULL", docID, baseID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
func (m *KnowledgeDocumentRepository) SelectByID(docID string) (*entity.KnowledgeDocumentEntity, error) {
	var row entity.KnowledgeDocumentEntity
	err := m.db.Where("id = ? AND deleted_time IS NULL", docID).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
func (m *KnowledgeDocumentRepository) LockActiveByID(docID string) (*entity.KnowledgeDocumentEntity, error) {
	return m.WithDB(m.db.Clauses(clause.Locking{Strength: "UPDATE"})).SelectByID(docID)
}

func (m *KnowledgeDocumentRepository) ListByBasePaged(baseID string, page, pageSize int) ([]entity.KnowledgeDocumentEntity, int64, error) {
	q := m.db.Model(&entity.KnowledgeDocumentEntity{}).Where("knowledge_base_id = ? AND deleted_time IS NULL", baseID)
	var total int64
	if err := q.Count(&total).Error; err != nil {
		return nil, 0, err
	}
	var rows []entity.KnowledgeDocumentEntity
	offset := max(0, (page-1)*pageSize)
	err := q.Order("updated_at DESC, id DESC").Limit(pageSize).Offset(offset).Find(&rows).Error
	return rows, total, err
}

type KnowledgeDocumentVersionRepository struct{ db *gorm.DB }

func NewKnowledgeDocumentVersionRepository(db *gorm.DB) *KnowledgeDocumentVersionRepository {
	return &KnowledgeDocumentVersionRepository{db: db}
}
func (m *KnowledgeDocumentVersionRepository) WithDB(tx *gorm.DB) *KnowledgeDocumentVersionRepository {
	return &KnowledgeDocumentVersionRepository{db: tx}
}
func (m *KnowledgeDocumentVersionRepository) Insert(e *entity.KnowledgeDocumentVersionEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeDocumentVersionRepository) UpdateByID(e *entity.KnowledgeDocumentVersionEntity) error {
	return m.db.Save(e).Error
}
func (m *KnowledgeDocumentVersionRepository) SelectByID(id string) (*entity.KnowledgeDocumentVersionEntity, error) {
	var row entity.KnowledgeDocumentVersionEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}
func (m *KnowledgeDocumentVersionRepository) ListByDocumentID(docID string) ([]entity.KnowledgeDocumentVersionEntity, error) {
	var rows []entity.KnowledgeDocumentVersionEntity
	err := m.db.Where("document_id = ?", docID).Order("created_at DESC, id DESC").Find(&rows).Error
	return rows, err
}
func (m *KnowledgeDocumentVersionRepository) SelectByIDs(ids []string) (map[string]entity.KnowledgeDocumentVersionEntity, error) {
	out := map[string]entity.KnowledgeDocumentVersionEntity{}
	if len(ids) == 0 {
		return out, nil
	}
	var rows []entity.KnowledgeDocumentVersionEntity
	if err := m.db.Where("id IN ?", ids).Find(&rows).Error; err != nil {
		return nil, err
	}
	for _, r := range rows {
		out[r.ID] = r
	}
	return out, nil
}

type KnowledgeSourceRepository struct{ db *gorm.DB }

func NewKnowledgeSourceRepository(db *gorm.DB) *KnowledgeSourceRepository {
	return &KnowledgeSourceRepository{db: db}
}
func (m *KnowledgeSourceRepository) WithDB(tx *gorm.DB) *KnowledgeSourceRepository {
	return &KnowledgeSourceRepository{db: tx}
}
func (m *KnowledgeSourceRepository) Insert(e *entity.KnowledgeSourceEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeSourceRepository) SelectByID(id string) (*entity.KnowledgeSourceEntity, error) {
	var row entity.KnowledgeSourceEntity
	err := m.db.Where("id = ?", id).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type KnowledgeChunkRepository struct{ db *gorm.DB }

func NewKnowledgeChunkRepository(db *gorm.DB) *KnowledgeChunkRepository { return &KnowledgeChunkRepository{db: db} }
func (m *KnowledgeChunkRepository) WithDB(tx *gorm.DB) *KnowledgeChunkRepository {
	return &KnowledgeChunkRepository{db: tx}
}

type ChunkInsertRow struct {
	Entity       entity.KnowledgeChunkEntity
	SearchTokens string
}

func (m *KnowledgeChunkRepository) InsertBatch(chunks []ChunkInsertRow) error {
	if len(chunks) == 0 {
		return nil
	}
	return m.db.Transaction(func(tx *gorm.DB) error {
		for _, item := range chunks {
			c := item.Entity
			var vecArg any
			if c.Embedding.Valid {
				vecArg = c.Embedding
			}
			if err := tx.Exec(
				`INSERT INTO knowledge_chunks (id, document_id, version_id, ordinal, content, locator, token_count, search_document, embedding)
				 VALUES (?, ?, ?, ?, ?, ?, ?, to_tsvector('simple', ?), ?)`,
				c.ID, c.DocumentID, c.VersionID, c.Ordinal, c.Content, c.Locator, c.TokenCount, item.SearchTokens, vecArg,
			).Error; err != nil {
				return err
			}
		}
		return nil
	})
}
func (m *KnowledgeChunkRepository) DeleteByVersionID(versionID string) error {
	return m.db.Where("version_id = ?", versionID).Delete(&entity.KnowledgeChunkEntity{}).Error
}

func (m *KnowledgeChunkRepository) SelectByIDAndBase(chunkID, baseID string) (*ScoredChunkRow, error) {
	var row ScoredChunkRow
	err := m.db.Raw(
		`SELECT c.id, d.knowledge_base_id, c.document_id, d.title AS document_title,
		        c.version_id, c.ordinal AS chunk_index, c.content, c.locator, 1.0 AS score
		 FROM knowledge_chunks c
		 INNER JOIN knowledge_documents d ON d.id = c.document_id AND d.deleted_time IS NULL
		 WHERE c.id = ? AND d.knowledge_base_id = ?
		 LIMIT 1`,
		chunkID, baseID,
	).Scan(&row).Error
	if err != nil {
		return nil, err
	}
	if row.ChunkID == "" {
		return nil, nil
	}
	return &row, nil
}

type ScoredChunkRow struct {
	ChunkID         string              `gorm:"column:id"`
	KnowledgeBaseID string              `gorm:"column:knowledge_base_id"`
	DocumentID      string              `gorm:"column:document_id"`
	DocumentTitle   string              `gorm:"column:document_title"`
	VersionID       string              `gorm:"column:version_id"`
	ChunkIndex      int                 `gorm:"column:chunk_index"`
	Content         string              `gorm:"column:content"`
	Locator         typehandler.JSONMap `gorm:"column:locator"`
	Score           float64             `gorm:"column:score"`
}

func (m *KnowledgeChunkRepository) SearchFullText(baseIDs []string, tsQuery string, limit int) ([]ScoredChunkRow, error) {
	if len(baseIDs) == 0 || tsQuery == "" {
		return nil, nil
	}
	var rows []ScoredChunkRow
	err := m.db.Raw(
		`WITH keyword_query AS (
		   SELECT string_agg(term::text, ' | ')::tsquery AS query
		   FROM (
		     SELECT DISTINCT plainto_tsquery('simple', word) AS term
		     FROM regexp_split_to_table(?, '[[:space:]]+') AS word
		   ) AS terms
		   WHERE numnode(term) > 0
		 )
		 SELECT c.id, d.knowledge_base_id, c.document_id, d.title AS document_title,
		        c.version_id, c.ordinal AS chunk_index, c.content, c.locator,
		        ts_rank_cd(c.search_document, k.query) AS score
		 FROM knowledge_chunks c CROSS JOIN keyword_query k
		 INNER JOIN knowledge_documents d ON d.id = c.document_id AND d.active_version_id = c.version_id AND d.deleted_time IS NULL
		 WHERE d.knowledge_base_id IN ?
		   AND c.search_document @@ k.query
		 ORDER BY score DESC
		 LIMIT ?`,
		tsQuery, baseIDs, limit,
	).Scan(&rows).Error
	return rows, err
}

func (m *KnowledgeChunkRepository) SearchVector(baseIDs []string, vectorLiteral string, profileID string, limit int) ([]ScoredChunkRow, error) {
	if len(baseIDs) == 0 || vectorLiteral == "" {
		return nil, nil
	}
	var rows []ScoredChunkRow
	sql := `SELECT c.id, d.knowledge_base_id, c.document_id, d.title AS document_title,
	               c.version_id, c.ordinal AS chunk_index, c.content, c.locator,
	               (1.0 - (c.embedding <=> ?::vector)) AS score
	        FROM knowledge_chunks c
	        INNER JOIN knowledge_documents d ON d.id = c.document_id AND d.active_version_id = c.version_id AND d.deleted_time IS NULL
	        INNER JOIN knowledge_document_versions v ON v.id = c.version_id
	        WHERE d.knowledge_base_id IN ? AND c.embedding IS NOT NULL`
	args := []any{vectorLiteral, baseIDs}
	if profileID != "" {
		sql += " AND v.profile_id = ?"
		args = append(args, profileID)
	}
	sql += " ORDER BY c.embedding <=> ?::vector ASC LIMIT ?"
	args = append(args, vectorLiteral, limit)
	err := m.db.Raw(sql, args...).Scan(&rows).Error
	return rows, err
}

type KnowledgeJobRepository struct{ db *gorm.DB }

func NewKnowledgeJobRepository(db *gorm.DB) *KnowledgeJobRepository { return &KnowledgeJobRepository{db: db} }
func (m *KnowledgeJobRepository) WithDB(tx *gorm.DB) *KnowledgeJobRepository {
	return &KnowledgeJobRepository{db: tx}
}
func (m *KnowledgeJobRepository) Insert(e *entity.KnowledgeJobEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeJobRepository) UpdateByID(e *entity.KnowledgeJobEntity) error {
	return m.db.Save(e).Error
}

// WithClaim commits changes only while this worker still owns the job.
func (m *KnowledgeJobRepository) WithClaim(job *entity.KnowledgeJobEntity, apply func(*gorm.DB) error) error {
	return m.db.Transaction(func(tx *gorm.DB) error {
		var current entity.KnowledgeJobEntity
		err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).
			Where("id = ? AND state = 'processing' AND fencing_token = ?", job.ID, job.FencingToken).
			Take(&current).Error
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil
		}
		if err != nil {
			return err
		}
		return apply(tx)
	})
}

func (m *KnowledgeJobRepository) RenewLease(ctx context.Context, id string, fence int, until time.Time) (bool, error) {
	result := m.db.WithContext(ctx).Model(&entity.KnowledgeJobEntity{}).
		Where("id = ? AND state = 'processing' AND fencing_token = ?", id, fence).
		Update("lease_until", until)
	return result.RowsAffected == 1, result.Error
}

func (m *KnowledgeJobRepository) ClaimNextPending(workerID string, leaseUntil, now time.Time) (*entity.KnowledgeJobEntity, error) {
	var job entity.KnowledgeJobEntity
	err := m.db.Transaction(func(tx *gorm.DB) error {
		err := tx.Raw(
			`SELECT * FROM knowledge_jobs
			 WHERE (state IN ('queued', 'retry') AND next_attempt_at <= ?) OR (state = 'processing' AND lease_until < ?)
			 ORDER BY next_attempt_at ASC, created_at ASC
			 FOR UPDATE SKIP LOCKED
			 LIMIT 1`,
			now, now,
		).Scan(&job).Error
		if err != nil {
			return err
		}
		if job.ID == "" {
			return nil
		}
		job.State = "processing"
		job.LeaseUntil = &leaseUntil
		job.Attempt++
		job.FencingToken++
		job.UpdatedAt = now
		if err := tx.Save(&job).Error; err != nil {
			return err
		}
		if job.Kind == "index" {
			return tx.Model(&entity.KnowledgeDocumentVersionEntity{}).
				Where("id = ? AND state = 'queued'", job.TargetID).Update("state", "processing").Error
		}
		return nil
	})
	if err != nil || job.ID == "" {
		return nil, err
	}
	return &job, nil
}

type KnowledgeRequestRepository struct{ db *gorm.DB }

func NewKnowledgeRequestRepository(db *gorm.DB) *KnowledgeRequestRepository {
	return &KnowledgeRequestRepository{db: db}
}
func (m *KnowledgeRequestRepository) WithDB(tx *gorm.DB) *KnowledgeRequestRepository {
	return &KnowledgeRequestRepository{db: tx}
}
func (m *KnowledgeRequestRepository) Insert(e *entity.KnowledgeRequestEntity) error {
	return m.db.Create(e).Error
}
func (m *KnowledgeRequestRepository) FindByIdempotency(ownerID, operation, requestKey string) (*entity.KnowledgeRequestEntity, error) {
	var row entity.KnowledgeRequestEntity
	err := m.db.Where("owner_id = ? AND operation = ? AND request_key = ?", ownerID, operation, requestKey).First(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil, nil
	}
	return &row, err
}

type ProjectKnowledgeBaseRepository struct{ db *gorm.DB }

func NewProjectKnowledgeBaseRepository(db *gorm.DB) *ProjectKnowledgeBaseRepository {
	return &ProjectKnowledgeBaseRepository{db: db}
}
func (m *ProjectKnowledgeBaseRepository) WithDB(tx *gorm.DB) *ProjectKnowledgeBaseRepository {
	return &ProjectKnowledgeBaseRepository{db: tx}
}
func (m *ProjectKnowledgeBaseRepository) ListBaseIDsByProject(projectID, ownerID string) ([]string, error) {
	var ids []string
	err := m.db.Raw(
		"SELECT knowledge_base_id FROM project_knowledge_bases WHERE project_id = ? AND owner_id = ? ORDER BY created_at ASC",
		projectID, ownerID,
	).Scan(&ids).Error
	return ids, err
}
func (m *ProjectKnowledgeBaseRepository) Upsert(e *entity.ProjectKnowledgeBaseEntity) error {
	return m.db.Clauses(clause.OnConflict{DoNothing: true}).Create(e).Error
}
func (m *ProjectKnowledgeBaseRepository) Delete(projectID, baseID, ownerID string) error {
	return m.db.Where("project_id = ? AND knowledge_base_id = ? AND owner_id = ?", projectID, baseID, ownerID).
		Delete(&entity.ProjectKnowledgeBaseEntity{}).Error
}
