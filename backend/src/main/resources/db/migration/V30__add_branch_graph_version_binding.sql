-- 为 thread_branches 增加分支级 graph_version_id 绑定。
-- 允许为空；为空时运行时按顺序回退到 threads.default_graph_version_id。

ALTER TABLE thread_branches
    ADD COLUMN IF NOT EXISTS graph_version_id VARCHAR(64) NULL
        REFERENCES graph_versions (id) ON DELETE RESTRICT;

CREATE INDEX IF NOT EXISTS ix_thread_branches_graph_version_id
    ON thread_branches (graph_version_id)
    WHERE graph_version_id IS NOT NULL;
