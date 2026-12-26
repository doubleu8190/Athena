-- 阶段 5：Eval 评测闭环（Checkpoint 快照导入、分叉回放、多版本 A/B 实验与图轨迹字段）

-- 1. 不可变脱敏 Checkpoint 基线快照表
CREATE TABLE eval_checkpoint_snapshots (
    id                       VARCHAR(64)  PRIMARY KEY,
    source_thread_id         VARCHAR(64)  NULL,
    source_run_id            VARCHAR(64)  NULL,
    source_checkpoint_id     VARCHAR(64)  NULL,
    source_checkpoint_ns     VARCHAR(512) NOT NULL DEFAULT '',
    source_graph_version_id  VARCHAR(64)  NOT NULL REFERENCES graph_versions(id),
    entry_node_id            VARCHAR(128) NULL,
    superstep                INTEGER      NOT NULL DEFAULT 0,
    redaction_applied        BOOLEAN      NOT NULL DEFAULT TRUE,
    redaction_summary_json   JSONB        NOT NULL DEFAULT '[]'::jsonb,
    channel_versions_json    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    checkpoint_metadata_json JSONB        NOT NULL DEFAULT '{}'::jsonb,
    next_frontier_json       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    blobs_bundle_json        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    artifacts_bundle_json    JSONB        NOT NULL DEFAULT '[]'::jsonb,
    subgraph_snapshots_json  JSONB        NOT NULL DEFAULT '[]'::jsonb,
    created_by               VARCHAR(128) NOT NULL,
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX ix_eval_ckpt_snapshots_source
    ON eval_checkpoint_snapshots (source_thread_id, source_checkpoint_id);

-- 2. 用例草稿与版本用例增加来源模式与快照关联
ALTER TABLE eval_case_drafts
    ADD COLUMN case_kind VARCHAR(32) NOT NULL DEFAULT 'conversation'
        CHECK (case_kind IN ('conversation', 'checkpoint_fork')),
    ADD COLUMN checkpoint_snapshot_id VARCHAR(64) NULL
        REFERENCES eval_checkpoint_snapshots(id);

ALTER TABLE eval_version_cases
    ADD COLUMN case_kind VARCHAR(32) NOT NULL DEFAULT 'conversation'
        CHECK (case_kind IN ('conversation', 'checkpoint_fork')),
    ADD COLUMN checkpoint_snapshot_id VARCHAR(64) NULL
        REFERENCES eval_checkpoint_snapshots(id);

-- 3. 多版本 A/B 实验主表与变体表
CREATE TABLE eval_experiments (
    id                 VARCHAR(64)  PRIMARY KEY,
    name               VARCHAR(256) NOT NULL,
    description        TEXT         NULL,
    mode               VARCHAR(32)  NOT NULL
        CHECK (mode IN ('dataset_ab', 'checkpoint_fork_replay')),
    dataset_id         VARCHAR(64)  NULL REFERENCES eval_datasets(id) ON DELETE SET NULL,
    dataset_version_id VARCHAR(64)  NULL REFERENCES eval_dataset_versions(id) ON DELETE SET NULL,
    control_variant_id VARCHAR(64)  NULL,
    status             VARCHAR(24)  NOT NULL
        CHECK (status IN ('queued', 'running', 'completed', 'partial_failed', 'failed', 'cancelled')),
    summary_diff_json  JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_by         VARCHAR(128) NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at        TIMESTAMPTZ  NULL
);
CREATE INDEX ix_eval_experiments_created ON eval_experiments (created_at DESC);

CREATE TABLE eval_experiment_variants (
    id                         VARCHAR(64)  PRIMARY KEY,
    experiment_id              VARCHAR(64)  NOT NULL REFERENCES eval_experiments(id) ON DELETE CASCADE,
    variant_key                VARCHAR(64)  NOT NULL,
    label                      VARCHAR(128) NOT NULL,
    is_control                 BOOLEAN      NOT NULL DEFAULT FALSE,
    eval_run_id                VARCHAR(64)  NOT NULL REFERENCES eval_runs(id) ON DELETE CASCADE,
    override_graph_version_id  VARCHAR(64)  NULL REFERENCES graph_versions(id),
    override_model_profile_id  VARCHAR(64)  NULL,
    override_prompt_version_id VARCHAR(64)  NULL,
    execution_overrides_json   JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at                 TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_eval_exp_variant_key UNIQUE (experiment_id, variant_key)
);
CREATE INDEX ix_eval_exp_variants_exp ON eval_experiment_variants (experiment_id);

-- 4. eval_runs 关联实验与变体标识
ALTER TABLE eval_runs
    ADD COLUMN experiment_id VARCHAR(64) NULL REFERENCES eval_experiments(id) ON DELETE SET NULL,
    ADD COLUMN variant_key   VARCHAR(64) NULL;

-- 5. eval_trials 关联隔离 Thread / Branch / Checkpoint 轨迹
ALTER TABLE eval_trials
    ADD COLUMN thread_id              VARCHAR(64) NULL REFERENCES threads(id) ON DELETE SET NULL,
    ADD COLUMN branch_id              VARCHAR(64) NULL REFERENCES thread_branches(id) ON DELETE SET NULL,
    ADD COLUMN base_checkpoint_id     VARCHAR(64) NULL,
    ADD COLUMN head_checkpoint_id     VARCHAR(64) NULL,
    ADD COLUMN graph_version_id       VARCHAR(64) NULL REFERENCES graph_versions(id),
    ADD COLUMN superstep_count        INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN visited_nodes_json     JSONB       NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN visited_subgraphs_json JSONB       NOT NULL DEFAULT '[]'::jsonb;
CREATE INDEX ix_eval_trials_thread_branch ON eval_trials (thread_id, branch_id);
