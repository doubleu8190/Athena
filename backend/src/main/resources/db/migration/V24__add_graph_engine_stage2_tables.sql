-- Athena Graph Engine 阶段 2 基座 Schema（GraphStore 与事务内 CQRS 读模型表）。

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE graph_store_items (
    namespace       TEXT[]       NOT NULL,
    namespace_path  VARCHAR(512) NOT NULL,
    item_key        VARCHAR(256) NOT NULL,
    value           JSONB        NOT NULL,
    search_text     TEXT         NOT NULL DEFAULT '',
    metadata        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    acl             JSONB        NOT NULL DEFAULT '{}'::jsonb,
    embedding_ref   VARCHAR(128) NULL,
    version         BIGINT       NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (namespace_path, item_key),
    CONSTRAINT ck_graph_store_version CHECK (version >= 1)
);
CREATE INDEX ix_graph_store_ns_prefix
    ON graph_store_items (namespace_path varchar_pattern_ops, updated_at DESC);
CREATE INDEX ix_graph_store_namespace_gin
    ON graph_store_items USING GIN (namespace);
CREATE INDEX ix_graph_store_search_trgm
    ON graph_store_items USING GIN (search_text gin_trgm_ops);

CREATE TABLE conversation_messages_view (
    id             VARCHAR(64)  PRIMARY KEY,
    thread_id      VARCHAR(64)  NOT NULL,
    branch_id      VARCHAR(64)  NOT NULL,
    run_id         VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    checkpoint_id  VARCHAR(64)  NOT NULL,
    sequence       BIGINT       NOT NULL,
    role           VARCHAR(24)  NOT NULL,
    status         VARCHAR(24)  NOT NULL,
    parts          JSONB        NOT NULL,
    metadata       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    completed_at   TIMESTAMPTZ  NULL,
    CONSTRAINT uq_conv_msg_view_branch_seq UNIQUE (branch_id, sequence),
    CONSTRAINT ck_conv_msg_view_seq CHECK (sequence >= 1),
    CONSTRAINT ck_conv_msg_view_role CHECK (role IN ('USER', 'ASSISTANT', 'INTERACTION')),
    CONSTRAINT ck_conv_msg_view_status CHECK (status IN ('STREAMING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    CONSTRAINT fk_conv_msg_view_branch_thread
        FOREIGN KEY (branch_id, thread_id)
        REFERENCES thread_branches (id, thread_id)
        ON DELETE CASCADE
);
CREATE INDEX ix_conv_msg_view_thread_branch_seq
    ON conversation_messages_view (thread_id, branch_id, sequence ASC);

CREATE TABLE tool_call_audit (
    id                  VARCHAR(64)  PRIMARY KEY,
    thread_id           VARCHAR(64)  NOT NULL,
    branch_id           VARCHAR(64)  NOT NULL,
    run_id              VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    checkpoint_ns       VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id       VARCHAR(64)  NOT NULL,
    tool_id             VARCHAR(128) NOT NULL,
    proposed_arguments  JSONB        NOT NULL DEFAULT '{}'::jsonb,
    approved_arguments  JSONB        NULL,
    approved_by         VARCHAR(128) NULL REFERENCES users (id) ON DELETE SET NULL,
    approved_at         TIMESTAMPTZ  NULL,
    result_artifact_id  VARCHAR(64)  NULL REFERENCES graph_artifacts (id) ON DELETE SET NULL,
    status              VARCHAR(24)  NOT NULL,
    duration_ms         BIGINT       NULL,
    error_code          VARCHAR(128) NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_tool_call_audit_status CHECK (
        status IN ('PENDING_APPROVAL', 'EXECUTING', 'COMPLETED', 'FAILED', 'REJECTED', 'CANCELLED', 'UNKNOWN')
    ),
    CONSTRAINT ck_tool_call_audit_duration CHECK (duration_ms IS NULL OR duration_ms >= 0),
    CONSTRAINT fk_tool_call_audit_branch_thread
        FOREIGN KEY (branch_id, thread_id)
        REFERENCES thread_branches (id, thread_id)
        ON DELETE CASCADE
);
CREATE INDEX ix_tool_call_audit_run ON tool_call_audit (run_id, created_at ASC);
CREATE INDEX ix_tool_call_audit_thread_tool ON tool_call_audit (thread_id, tool_id, created_at DESC);

CREATE TABLE run_step_metrics (
    id                   VARCHAR(64)  PRIMARY KEY,
    thread_id            VARCHAR(64)  NOT NULL,
    branch_id            VARCHAR(64)  NOT NULL,
    run_id               VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    checkpoint_ns        VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id        VARCHAR(64)  NOT NULL,
    superstep            INTEGER      NOT NULL,
    node_id              VARCHAR(128) NOT NULL,
    execution_epoch      BIGINT       NOT NULL,
    duration_ms          BIGINT       NOT NULL,
    ttft_ms              BIGINT       NULL,
    input_tokens         INTEGER      NOT NULL DEFAULT 0,
    cached_input_tokens  INTEGER      NOT NULL DEFAULT 0,
    output_tokens        INTEGER      NOT NULL DEFAULT 0,
    status               VARCHAR(24)  NOT NULL,
    error_code           VARCHAR(128) NULL,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_run_step_metrics_superstep CHECK (superstep >= 0),
    CONSTRAINT ck_run_step_metrics_epoch CHECK (execution_epoch >= 1),
    CONSTRAINT ck_run_step_metrics_duration CHECK (duration_ms >= 0),
    CONSTRAINT ck_run_step_metrics_status CHECK (status IN ('SUCCEEDED', 'INTERRUPTED', 'FAILED', 'CANCELLED')),
    CONSTRAINT fk_run_step_metrics_branch_thread
        FOREIGN KEY (branch_id, thread_id)
        REFERENCES thread_branches (id, thread_id)
        ON DELETE CASCADE
);
CREATE INDEX ix_run_step_metrics_run_step ON run_step_metrics (run_id, superstep ASC, created_at ASC);
CREATE INDEX ix_run_step_metrics_thread_created ON run_step_metrics (thread_id, created_at DESC);
