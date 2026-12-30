-- 扩展工具副作用账本：保存完整调用内容与人工/系统对账状态。
-- 兼容说明：既有历史行新增列取空默认值（arguments_sha256='' 等），
-- 应用层 ToolEffectLedgerSupport.findExisting 兼容旧版含 checkpoint_id 的幂等键，
-- 且 matchesInvocation 对空 arguments_sha256 放行不误报参数冲突。
ALTER TABLE tool_effect_ledger
    ADD COLUMN checkpoint_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN task_id VARCHAR(128) NOT NULL DEFAULT '',
    ADD COLUMN tool_call_seq INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN protocol_tool_call_id VARCHAR(128) NULL,
    ADD COLUMN function_name VARCHAR(128) NOT NULL DEFAULT '',
    ADD COLUMN tool_kind VARCHAR(32) NOT NULL DEFAULT '',
    ADD COLUMN side_effect_level VARCHAR(24) NOT NULL DEFAULT '',
    ADD COLUMN arguments_json TEXT NOT NULL DEFAULT '{}',
    ADD COLUMN proposed_arguments_json TEXT NOT NULL DEFAULT '{}',
    ADD COLUMN arguments_sha256 CHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN worker_id VARCHAR(64) NULL,
    ADD COLUMN execution_epoch BIGINT NULL,
    ADD COLUMN reconciliation_status VARCHAR(24) NOT NULL DEFAULT 'NONE',
    ADD COLUMN reconciliation_reason VARCHAR(64) NULL,
    ADD COLUMN reconciliation_action VARCHAR(24) NULL,
    ADD COLUMN resolved_by VARCHAR(128) NULL,
    ADD COLUMN resolved_at TIMESTAMPTZ NULL,
    ADD COLUMN resolution_note TEXT NULL;

ALTER TABLE tool_effect_ledger
    ADD CONSTRAINT ck_tool_effect_ledger_reconciliation_status
        CHECK (reconciliation_status IN ('NONE', 'PENDING', 'RESOLVED'));

ALTER TABLE tool_effect_ledger
    ADD CONSTRAINT ck_tool_effect_ledger_reconciliation_action
        CHECK (
            reconciliation_action IS NULL
            OR reconciliation_action IN ('CONFIRMED', 'NOT_OCCURRED', 'ABORTED', 'SYSTEM')
        );

CREATE INDEX ix_tool_effect_ledger_reconciliation_pending
    ON tool_effect_ledger (reconciliation_status, created_at, idempotency_key)
    WHERE reconciliation_status = 'PENDING' AND status = 'UNKNOWN';

CREATE INDEX ix_tool_effect_ledger_unreconciled_active
    ON tool_effect_ledger (run_id)
    WHERE status IN ('IN_FLIGHT', 'UNKNOWN') AND reconciliation_status = 'NONE';
