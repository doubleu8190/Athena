-- Athena Graph Engine 阶段 1 基座 Schema（11 张独立图引擎表与 1 个全局 Blob 版本序列）。
-- 新引擎运行表命名为 graph_runs，与既有过程式 runs 表完全隔离，供阶段 2 切换后整表清理旧链路。

CREATE SEQUENCE seq_checkpoint_blob_version
    AS BIGINT
    START WITH 1
    INCREMENT BY 1
    CACHE 64;

CREATE TABLE graph_definitions (
    id                 VARCHAR(64)  PRIMARY KEY,
    slug               VARCHAR(128) NOT NULL,
    name               VARCHAR(256) NOT NULL,
    kind               VARCHAR(24)  NOT NULL,
    active_version_id  VARCHAR(64)  NULL,
    created_by         VARCHAR(128) NULL REFERENCES users (id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_graph_definitions_slug UNIQUE (slug),
    CONSTRAINT ck_graph_definitions_kind CHECK (kind IN ('CODE', 'DECLARATIVE'))
);

CREATE TABLE graph_versions (
    id            VARCHAR(64)  PRIMARY KEY,
    graph_id      VARCHAR(64)  NOT NULL REFERENCES graph_definitions (id) ON DELETE RESTRICT,
    version_no    INTEGER      NOT NULL,
    spec          JSONB        NOT NULL,
    ir_sha256     CHAR(64)     NOT NULL,
    status        VARCHAR(24)  NOT NULL,
    created_by    VARCHAR(128) NULL REFERENCES users (id) ON DELETE SET NULL,
    published_at  TIMESTAMPTZ  NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_graph_versions_graph_no UNIQUE (graph_id, version_no),
    CONSTRAINT uq_graph_versions_id_graph UNIQUE (id, graph_id),
    CONSTRAINT ck_graph_versions_no CHECK (version_no >= 1),
    CONSTRAINT ck_graph_versions_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    CONSTRAINT ck_graph_versions_published_at CHECK (
        (status = 'PUBLISHED' AND published_at IS NOT NULL)
        OR (status <> 'PUBLISHED')
    )
);
CREATE INDEX ix_graph_versions_graph_status ON graph_versions (graph_id, status, version_no DESC);

ALTER TABLE graph_definitions
    ADD CONSTRAINT fk_graph_definitions_active_version
    FOREIGN KEY (active_version_id, id)
    REFERENCES graph_versions (id, graph_id)
    ON DELETE RESTRICT;

CREATE TABLE threads (
    id                        VARCHAR(64)  PRIMARY KEY,
    session_id                VARCHAR(64)  NULL REFERENCES sessions (id) ON DELETE CASCADE,
    owner_id                  VARCHAR(128) NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    active_branch_id          VARCHAR(64)  NULL,
    default_graph_version_id  VARCHAR(64)  NULL REFERENCES graph_versions (id) ON DELETE RESTRICT,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_threads_session_id ON threads (session_id) WHERE session_id IS NOT NULL;
CREATE INDEX ix_threads_owner_updated ON threads (owner_id, updated_at DESC, id DESC);

CREATE TABLE thread_branches (
    id                      VARCHAR(64)  PRIMARY KEY,
    thread_id               VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    name                    VARCHAR(128) NOT NULL,
    base_checkpoint_id      VARCHAR(64)  NULL,
    head_checkpoint_id      VARCHAR(64)  NULL,
    created_from_branch_id  VARCHAR(64)  NULL,
    status                  VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_thread_branches_id_thread UNIQUE (id, thread_id),
    CONSTRAINT ck_thread_branches_status CHECK (status IN ('ACTIVE', 'ARCHIVED', 'EVAL')),
    CONSTRAINT fk_thread_branches_from_branch
        FOREIGN KEY (created_from_branch_id, thread_id)
        REFERENCES thread_branches (id, thread_id)
        ON DELETE RESTRICT
        DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX ix_thread_branches_thread_status ON thread_branches (thread_id, status, updated_at DESC, id DESC);

-- 使用延迟复合外键：拦截单独误删活跃分支，同时允许级联删除 threads 时在事务提交点统一收口。
ALTER TABLE threads
    ADD CONSTRAINT fk_threads_active_branch
    FOREIGN KEY (active_branch_id, id)
    REFERENCES thread_branches (id, thread_id)
    ON DELETE RESTRICT
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE graph_runs (
    id                     VARCHAR(64)  PRIMARY KEY,
    thread_id              VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    branch_id              VARCHAR(64)  NOT NULL,
    graph_version_id       VARCHAR(64)  NOT NULL REFERENCES graph_versions (id) ON DELETE RESTRICT,
    trigger_type           VARCHAR(32)  NOT NULL,
    trigger_payload        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    base_checkpoint_id     VARCHAR(64)  NULL,
    head_checkpoint_id     VARCHAR(64)  NULL,
    status                 VARCHAR(32)  NOT NULL,
    worker_id              VARCHAR(128) NULL,
    execution_epoch        BIGINT       NOT NULL DEFAULT 0,
    max_attempts           INTEGER      NOT NULL DEFAULT 3,
    lease_expires_at       TIMESTAMPTZ  NULL,
    execution_deadline_at  TIMESTAMPTZ  NULL,
    cancel_requested_at    TIMESTAMPTZ  NULL,
    usage                  JSONB        NOT NULL DEFAULT '{}'::jsonb,
    error_code             VARCHAR(128) NULL,
    queued_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    started_at             TIMESTAMPTZ  NULL,
    finished_at            TIMESTAMPTZ  NULL,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_graph_runs_trigger_type CHECK (
        trigger_type IN ('USER_MESSAGE', 'RESUME_INTERRUPT', 'FORK_RETRY', 'EVAL_REPLAY')
    ),
    CONSTRAINT ck_graph_runs_status CHECK (
        status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING', 'COMPLETED', 'FAILED', 'CANCELLED')
    ),
    CONSTRAINT ck_graph_runs_epoch CHECK (execution_epoch >= 0),
    CONSTRAINT ck_graph_runs_max_attempts CHECK (max_attempts >= 1),
    CONSTRAINT fk_graph_runs_branch_thread
        FOREIGN KEY (branch_id, thread_id)
        REFERENCES thread_branches (id, thread_id)
        ON DELETE CASCADE
) WITH (fillfactor = 80);
CREATE UNIQUE INDEX uq_graph_runs_active_branch
    ON graph_runs (branch_id)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING');
CREATE INDEX ix_graph_runs_queue ON graph_runs (queued_at ASC, id ASC) WHERE status = 'QUEUED';
CREATE INDEX ix_graph_runs_lease ON graph_runs (lease_expires_at) WHERE status IN ('RUNNING', 'CANCELLING');
CREATE INDEX ix_graph_runs_deadline ON graph_runs (execution_deadline_at) WHERE status IN ('RUNNING', 'CANCELLING');
CREATE INDEX ix_graph_runs_thread_branch ON graph_runs (thread_id, branch_id, created_at DESC, id DESC);

CREATE TABLE checkpoints (
    thread_id             VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    checkpoint_ns         VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id         VARCHAR(64)  NOT NULL,
    parent_checkpoint_id  VARCHAR(64)  NULL,
    graph_version_id      VARCHAR(64)  NOT NULL REFERENCES graph_versions (id) ON DELETE RESTRICT,
    run_id                VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    superstep             INTEGER      NOT NULL,
    status                VARCHAR(24)  NOT NULL DEFAULT 'COMMITTED',
    channel_versions      JSONB        NOT NULL,
    versions_seen         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    next_frontier         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    metadata              JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id),
    CONSTRAINT ck_checkpoints_superstep CHECK (superstep >= 0),
    CONSTRAINT ck_checkpoints_status CHECK (status IN ('COMMITTED', 'INTERRUPTED')),
    CONSTRAINT fk_checkpoints_parent
        FOREIGN KEY (thread_id, checkpoint_ns, parent_checkpoint_id)
        REFERENCES checkpoints (thread_id, checkpoint_ns, checkpoint_id)
        ON DELETE RESTRICT
        DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX ix_checkpoints_parent ON checkpoints (thread_id, checkpoint_ns, parent_checkpoint_id);
CREATE INDEX ix_checkpoints_run_ns_step ON checkpoints (run_id, checkpoint_ns, superstep);
CREATE INDEX ix_checkpoints_thread_ns_created ON checkpoints (thread_id, checkpoint_ns, created_at DESC, checkpoint_id DESC);

CREATE TABLE checkpoint_blobs (
    thread_id       VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    checkpoint_ns   VARCHAR(512) NOT NULL DEFAULT '',
    channel_name    VARCHAR(128) NOT NULL,
    version         BIGINT       NOT NULL,
    codec           VARCHAR(64)  NOT NULL,
    schema_version  INTEGER      NOT NULL DEFAULT 1,
    payload_sha256  CHAR(64)     NOT NULL,
    byte_size       BIGINT       NOT NULL,
    payload_bytes   BYTEA        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, channel_name, version),
    CONSTRAINT ck_checkpoint_blobs_version CHECK (version >= 1),
    CONSTRAINT ck_checkpoint_blobs_schema_version CHECK (schema_version >= 1),
    CONSTRAINT ck_checkpoint_blobs_byte_size CHECK (byte_size >= 0)
);

-- 不建指向 checkpoints 的外键：并发任务完成即增量写入 checkpoint_writes，先于 Superstep 屏障创建对应 checkpoints 行。
CREATE TABLE checkpoint_writes (
    thread_id      VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    checkpoint_ns  VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id  VARCHAR(64)  NOT NULL,
    run_id         VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    superstep      INTEGER      NOT NULL,
    task_id        VARCHAR(128) NOT NULL,
    write_idx      INTEGER      NOT NULL,
    write_kind     VARCHAR(24)  NOT NULL,
    channel_name   VARCHAR(128) NOT NULL,
    value          JSONB        NOT NULL,
    task_path      VARCHAR(512) NOT NULL DEFAULT '',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx),
    CONSTRAINT ck_checkpoint_writes_superstep CHECK (superstep >= 0),
    CONSTRAINT ck_checkpoint_writes_idx CHECK (write_idx >= 0),
    CONSTRAINT ck_checkpoint_writes_kind CHECK (
        write_kind IN ('CHANNEL_WRITE', 'SEND', 'GOTO', 'INTERRUPT', 'TASK_COMPLETED', 'PARENT_COMMAND')
    )
);
CREATE INDEX ix_checkpoint_writes_run_ns_step ON checkpoint_writes (run_id, checkpoint_ns, superstep);

CREATE TABLE graph_artifacts (
    id              VARCHAR(64)  PRIMARY KEY,
    thread_id       VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    content_sha256  CHAR(64)     NOT NULL,
    mime_type       VARCHAR(128) NOT NULL,
    byte_size       BIGINT       NOT NULL,
    inline_text     TEXT         NULL,
    object_key      VARCHAR(512) NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_graph_artifacts_thread_sha UNIQUE (thread_id, content_sha256),
    CONSTRAINT ck_graph_artifacts_byte_size CHECK (byte_size >= 0),
    CONSTRAINT ck_graph_artifacts_storage CHECK ((inline_text IS NOT NULL) <> (object_key IS NOT NULL))
);
CREATE UNIQUE INDEX uq_graph_artifacts_object_key ON graph_artifacts (object_key) WHERE object_key IS NOT NULL;

CREATE TABLE interrupt_tickets (
    id                  VARCHAR(64)  PRIMARY KEY,
    thread_id           VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    run_id              VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    checkpoint_ns       VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id       VARCHAR(64)  NOT NULL,
    task_id             VARCHAR(128) NOT NULL,
    interrupt_type      VARCHAR(32)  NOT NULL,
    routing_policy      JSONB        NOT NULL,
    assigned_actor_ids  TEXT[]       NOT NULL DEFAULT '{}',
    assigned_role_ids   TEXT[]       NOT NULL DEFAULT '{}',
    payload             JSONB        NOT NULL,
    editable_schema     JSONB        NOT NULL DEFAULT '{}'::jsonb,
    status              VARCHAR(24)  NOT NULL,
    resolved_by         VARCHAR(128) NULL REFERENCES users (id) ON DELETE SET NULL,
    decision            JSONB        NULL,
    expires_at          TIMESTAMPTZ  NULL,
    resolved_at         TIMESTAMPTZ  NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_interrupt_tickets_type CHECK (
        interrupt_type IN ('TOOL_APPROVAL', 'USER_INPUT', 'PLAN_REVIEW', 'HUMAN_TASK', 'UNKNOWN_SIDE_EFFECT_CONFIRM')
    ),
    CONSTRAINT ck_interrupt_tickets_status CHECK (
        status IN ('PENDING', 'APPROVED', 'EDITED_APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    CONSTRAINT fk_interrupt_tickets_checkpoint
        FOREIGN KEY (thread_id, checkpoint_ns, checkpoint_id)
        REFERENCES checkpoints (thread_id, checkpoint_ns, checkpoint_id)
        ON DELETE CASCADE
);
CREATE INDEX ix_interrupt_tickets_pending_actors
    ON interrupt_tickets USING GIN (assigned_actor_ids)
    WHERE status = 'PENDING';
CREATE INDEX ix_interrupt_tickets_pending_roles
    ON interrupt_tickets USING GIN (assigned_role_ids)
    WHERE status = 'PENDING';
CREATE INDEX ix_interrupt_tickets_run_status ON interrupt_tickets (run_id, status);
CREATE INDEX ix_interrupt_tickets_pending_expires
    ON interrupt_tickets (expires_at)
    WHERE status = 'PENDING' AND expires_at IS NOT NULL;

CREATE TABLE tool_effect_ledger (
    idempotency_key  CHAR(64)     PRIMARY KEY,
    thread_id        VARCHAR(64)  NOT NULL REFERENCES threads (id) ON DELETE CASCADE,
    run_id           VARCHAR(64)  NOT NULL REFERENCES graph_runs (id) ON DELETE CASCADE,
    checkpoint_ns    VARCHAR(512) NOT NULL DEFAULT '',
    tool_id          VARCHAR(128) NOT NULL,
    status           VARCHAR(24)  NOT NULL,
    result_ref       VARCHAR(64)  NULL REFERENCES graph_artifacts (id) ON DELETE SET NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_tool_effect_ledger_status CHECK (
        status IN ('IN_FLIGHT', 'COMMITTED', 'FAILED', 'UNKNOWN')
    )
);
CREATE INDEX ix_tool_effect_ledger_run_status ON tool_effect_ledger (run_id, status);
