-- Athena Graph Engine 阶段 4：声明式图版本元数据、诊断快照与 Studio 调试查询索引。

ALTER TABLE graph_definitions
    ADD COLUMN IF NOT EXISTS description TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ NULL;

ALTER TABLE graph_versions
    ADD COLUMN IF NOT EXISTS change_summary TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS ui_layout_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS diagnostics_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX IF NOT EXISTS idx_checkpoints_thread_ns_step
    ON checkpoints (thread_id, checkpoint_ns, superstep ASC);

CREATE INDEX IF NOT EXISTS idx_run_step_metrics_run_ns_step
    ON run_step_metrics (run_id, checkpoint_ns, superstep ASC);
