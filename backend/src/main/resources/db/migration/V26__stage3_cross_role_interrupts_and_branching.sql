-- Athena Graph Engine 阶段 3：跨角色可编辑中断与全场景时间旅行 Schema 演进。

-- 1. 解除 session 级单活跃 Run 限制，允许同一会话下不同分支独立执行或处于等待态（保留 uq_graph_runs_active_branch）。
DROP INDEX IF EXISTS ix_graph_runs_session_active;

-- 2. 扩充 thread_branches，支持祖先链消息拼接与分叉元数据。
ALTER TABLE thread_branches
    ADD COLUMN IF NOT EXISTS fork_after_sequence BIGINT NULL,
    ADD COLUMN IF NOT EXISTS fork_reason         VARCHAR(32) NOT NULL DEFAULT 'ROOT',
    ADD COLUMN IF NOT EXISTS metadata            JSONB NOT NULL DEFAULT '{}'::jsonb;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_thread_branches_fork_reason'
    ) THEN
        ALTER TABLE thread_branches
            ADD CONSTRAINT ck_thread_branches_fork_reason
            CHECK (fork_reason IN ('ROOT', 'USER_EDIT', 'USER_RETRY', 'MODEL_SWITCH', 'ADMIN_DEBUG', 'EVAL_REPLAY'));
    END IF;
END $$;

-- 3. 扩充 interrupt_tickets，支持跨角色路由快照、会签/或签与超时策略。
ALTER TABLE interrupt_tickets
    ADD COLUMN IF NOT EXISTS initiator_id          VARCHAR(128) NULL REFERENCES users (id) ON DELETE RESTRICT,
    ADD COLUMN IF NOT EXISTS approval_mode         VARCHAR(16)  NOT NULL DEFAULT 'ANY',
    ADD COLUMN IF NOT EXISTS required_actor_ids    TEXT[]       NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS timeout_action        VARCHAR(24)  NOT NULL DEFAULT 'EXPIRE',
    ADD COLUMN IF NOT EXISTS escalation_policy     JSONB        NULL,
    ADD COLUMN IF NOT EXISTS summary_for_initiator VARCHAR(256) NULL,
    ADD COLUMN IF NOT EXISTS updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW();

UPDATE interrupt_tickets t
SET initiator_id = th.owner_id
FROM threads th
WHERE t.thread_id = th.id
  AND t.initiator_id IS NULL;

ALTER TABLE interrupt_tickets
    ALTER COLUMN initiator_id SET NOT NULL;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_interrupt_tickets_approval_mode'
    ) THEN
        ALTER TABLE interrupt_tickets
            ADD CONSTRAINT ck_interrupt_tickets_approval_mode
            CHECK (approval_mode IN ('ANY', 'ALL'));
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_interrupt_tickets_timeout_action'
    ) THEN
        ALTER TABLE interrupt_tickets
            ADD CONSTRAINT ck_interrupt_tickets_timeout_action
            CHECK (timeout_action IN ('EXPIRE', 'REJECT', 'ESCALATE'));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS ix_interrupt_tickets_initiator_created
    ON interrupt_tickets (initiator_id, created_at DESC, id DESC);

-- 4. 审批流转审计动作表（支持会签、转派、升级、超时与驳回历史）。
CREATE TABLE IF NOT EXISTS interrupt_ticket_actions (
    id              VARCHAR(64)  PRIMARY KEY,
    ticket_id       VARCHAR(64)  NOT NULL REFERENCES interrupt_tickets (id) ON DELETE CASCADE,
    actor_id        VARCHAR(128) NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    action_type     VARCHAR(24)  NOT NULL,
    edited_payload  JSONB        NULL,
    target_actor_id VARCHAR(128) NULL REFERENCES users (id) ON DELETE RESTRICT,
    comment         TEXT         NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_interrupt_ticket_actions_type CHECK (
        action_type IN ('APPROVE', 'EDIT_APPROVE', 'REJECT', 'REASSIGN', 'ESCALATE', 'EXPIRE', 'CANCEL')
    )
);
CREATE INDEX IF NOT EXISTS ix_interrupt_ticket_actions_ticket
    ON interrupt_ticket_actions (ticket_id, created_at ASC);

-- 5. 关联工具审计与审批票据。
ALTER TABLE tool_call_audit
    ADD COLUMN IF NOT EXISTS ticket_id VARCHAR(64) NULL REFERENCES interrupt_tickets (id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS ix_tool_call_audit_ticket
    ON tool_call_audit (ticket_id)
    WHERE ticket_id IS NOT NULL;

-- 6. 优化从消息定位 checkpoint 的分支索引。
CREATE INDEX IF NOT EXISTS ix_conv_msg_view_thread_branch_ckpt
    ON conversation_messages_view (thread_id, branch_id, checkpoint_id);
