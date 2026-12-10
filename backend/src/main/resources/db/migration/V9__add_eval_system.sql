-- 1. 既有表逻辑隔离扩展
ALTER TABLE sessions
    ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT 'user',
    ADD COLUMN eval_trial_id VARCHAR(64) NULL,
    ADD CONSTRAINT ck_sessions_origin CHECK (origin IN ('user', 'eval'));

CREATE INDEX ix_sessions_origin_owner_updated
    ON sessions (origin, owner_id, updated_at DESC, id DESC)
    WHERE deleted_time IS NULL;

ALTER TABLE runs
    ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT 'user',
    ADD COLUMN eval_trial_id VARCHAR(64) NULL,
    ADD CONSTRAINT ck_runs_origin CHECK (origin IN ('user', 'eval'));

CREATE INDEX ix_runs_origin_status_queued
    ON runs (origin, status, queued_at ASC, id ASC);

ALTER TABLE run_tool_calls
    ADD COLUMN mocked BOOLEAN NOT NULL DEFAULT false;

ALTER TABLE user_memories
    ADD COLUMN eval_trial_id VARCHAR(64) NULL;

CREATE INDEX ix_user_memories_eval_trial
    ON user_memories (eval_trial_id)
    WHERE eval_trial_id IS NOT NULL;

-- 2. 评测集主表
CREATE TABLE eval_datasets (
    id VARCHAR(64) PRIMARY KEY,
    slug VARCHAR(128) NOT NULL UNIQUE,
    name VARCHAR(200) NOT NULL,
    description TEXT NULL,
    latest_version_no INTEGER NOT NULL DEFAULT 0,
    draft_dirty BOOLEAN NOT NULL DEFAULT false,
    tags_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_by VARCHAR(128) NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_eval_datasets_updated ON eval_datasets (updated_at DESC, id DESC);

-- 3. 可编辑用例草稿表
CREATE TABLE eval_case_drafts (
    id VARCHAR(64) PRIMARY KEY,
    dataset_id VARCHAR(64) NOT NULL REFERENCES eval_datasets(id) ON DELETE CASCADE,
    case_key VARCHAR(128) NOT NULL,
    title VARCHAR(255) NOT NULL,
    category VARCHAR(64) NULL,
    severity VARCHAR(16) NOT NULL DEFAULT 'normal',
    enabled BOOLEAN NOT NULL DEFAULT true,
    context_setup_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    turns_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    tool_mocks_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    approval_policy_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    graders_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    source_session_id VARCHAR(64) NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_eval_case_drafts_dataset_key UNIQUE (dataset_id, case_key),
    CONSTRAINT ck_eval_case_drafts_severity CHECK (severity IN ('critical', 'normal', 'smoke'))
);

CREATE INDEX ix_eval_case_drafts_dataset_sort ON eval_case_drafts (dataset_id, sort_order ASC, created_at ASC);

-- 4. 不可变评测集版本快照表
CREATE TABLE eval_dataset_versions (
    id VARCHAR(64) PRIMARY KEY,
    dataset_id VARCHAR(64) NOT NULL REFERENCES eval_datasets(id) ON DELETE CASCADE,
    version_no INTEGER NOT NULL,
    snapshot_hash VARCHAR(64) NOT NULL,
    case_count INTEGER NOT NULL DEFAULT 0,
    changelog TEXT NULL,
    created_by VARCHAR(128) NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_eval_dataset_versions_no UNIQUE (dataset_id, version_no)
);

CREATE INDEX ix_eval_dataset_versions_dataset ON eval_dataset_versions (dataset_id, version_no DESC);

-- 5. 版本冻结用例快照表
CREATE TABLE eval_version_cases (
    id VARCHAR(64) PRIMARY KEY,
    dataset_version_id VARCHAR(64) NOT NULL REFERENCES eval_dataset_versions(id) ON DELETE CASCADE,
    case_id VARCHAR(64) NOT NULL,
    case_key VARCHAR(128) NOT NULL,
    title VARCHAR(255) NOT NULL,
    category VARCHAR(64) NULL,
    severity VARCHAR(16) NOT NULL DEFAULT 'normal',
    sort_order INTEGER NOT NULL DEFAULT 0,
    payload_json JSONB NOT NULL
);

CREATE INDEX ix_eval_version_cases_ver_case ON eval_version_cases (dataset_version_id, case_id);
CREATE INDEX ix_eval_version_cases_ver_sort ON eval_version_cases (dataset_version_id, sort_order ASC, id ASC);

-- 6. 评测实验 / 回归任务表
CREATE TABLE eval_runs (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    dataset_id VARCHAR(64) NOT NULL REFERENCES eval_datasets(id) ON DELETE CASCADE,
    dataset_version_id VARCHAR(64) NOT NULL REFERENCES eval_dataset_versions(id) ON DELETE RESTRICT,
    baseline_run_id VARCHAR(64) NULL,
    is_baseline BOOLEAN NOT NULL DEFAULT false,
    target_config_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    judge_config_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    trials_per_case INTEGER NOT NULL DEFAULT 1,
    concurrency_limit INTEGER NOT NULL DEFAULT 2,
    budget_config_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    status VARCHAR(24) NOT NULL,
    summary_metrics_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    trigger_source VARCHAR(16) NOT NULL DEFAULT 'web',
    git_commit VARCHAR(64) NULL,
    triggered_by VARCHAR(128) NOT NULL REFERENCES users(id),
    started_at TIMESTAMPTZ NULL,
    finished_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_eval_runs_trials CHECK (trials_per_case >= 1 AND trials_per_case <= 10),
    CONSTRAINT ck_eval_runs_concurrency CHECK (concurrency_limit >= 1 AND concurrency_limit <= 32),
    CONSTRAINT ck_eval_runs_status CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'BUDGET_EXCEEDED')),
    CONSTRAINT ck_eval_runs_trigger_source CHECK (trigger_source IN ('web', 'cli', 'ci'))
);

CREATE INDEX ix_eval_runs_dataset_created ON eval_runs (dataset_id, created_at DESC, id DESC);
CREATE INDEX ix_eval_runs_status ON eval_runs (status, created_at ASC);

-- 7. 单条用例的单次采样执行表
CREATE TABLE eval_trials (
    id VARCHAR(64) PRIMARY KEY,
    eval_run_id VARCHAR(64) NOT NULL REFERENCES eval_runs(id) ON DELETE CASCADE,
    case_id VARCHAR(64) NOT NULL,
    version_case_id VARCHAR(64) NOT NULL REFERENCES eval_version_cases(id) ON DELETE RESTRICT,
    trial_index INTEGER NOT NULL,
    session_id VARCHAR(64) NULL,
    run_ids_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    status VARCHAR(24) NOT NULL,
    latency_ms BIGINT NULL,
    input_tokens INTEGER NOT NULL DEFAULT 0,
    output_tokens INTEGER NOT NULL DEFAULT 0,
    total_cost_usd NUMERIC(12, 6) NOT NULL DEFAULT 0,
    trajectory_summary_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    auto_score NUMERIC(5, 4) NULL,
    auto_passed BOOLEAN NULL,
    human_override_score NUMERIC(5, 4) NULL,
    human_override_passed BOOLEAN NULL,
    final_passed BOOLEAN NULL,
    error_message TEXT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ NULL,
    CONSTRAINT ck_eval_trials_status CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'TIMEOUT', 'CANCELLED'))
);

CREATE INDEX ix_eval_trials_run_status ON eval_trials (eval_run_id, status, created_at ASC, id ASC);
CREATE INDEX ix_eval_trials_run_case ON eval_trials (eval_run_id, case_id, trial_index ASC);

-- 8. 评分明细表
CREATE TABLE eval_grader_results (
    id VARCHAR(64) PRIMARY KEY,
    trial_id VARCHAR(64) NOT NULL REFERENCES eval_trials(id) ON DELETE CASCADE,
    grader_name VARCHAR(128) NOT NULL,
    grader_type VARCHAR(16) NOT NULL,
    score NUMERIC(6, 4) NOT NULL,
    max_score NUMERIC(6, 4) NOT NULL DEFAULT 1.0,
    passed BOOLEAN NOT NULL,
    reasoning TEXT NULL,
    evidence_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    judge_model_id VARCHAR(64) NULL,
    reviewer_id VARCHAR(128) NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_eval_grader_results_type CHECK (grader_type IN ('rule', 'llm_judge', 'human'))
);

CREATE INDEX ix_eval_grader_results_trial ON eval_grader_results (trial_id, created_at ASC);
