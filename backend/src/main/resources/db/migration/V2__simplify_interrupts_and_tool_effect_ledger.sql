-- 将 4cbee59f 中对中断票据与工具副作用账本的简化变更拆分为独立 V2 迁移，保证存量库平滑升级。

DROP TABLE IF EXISTS interrupt_ticket_actions;

UPDATE interrupt_tickets
SET status = 'CANCELLED'
WHERE status = 'EXPIRED';

ALTER TABLE interrupt_tickets
    DROP CONSTRAINT IF EXISTS interrupt_tickets_initiator_id_fkey,
    DROP CONSTRAINT IF EXISTS interrupt_tickets_resolved_by_fkey,
    DROP CONSTRAINT IF EXISTS ck_interrupt_tickets_approval_mode,
    DROP CONSTRAINT IF EXISTS ck_interrupt_tickets_timeout_action,
    DROP CONSTRAINT IF EXISTS ck_interrupt_tickets_status;

DROP INDEX IF EXISTS ix_interrupt_tickets_initiator_created;
DROP INDEX IF EXISTS ix_interrupt_tickets_pending_actors;
DROP INDEX IF EXISTS ix_interrupt_tickets_pending_expires;
DROP INDEX IF EXISTS ix_interrupt_tickets_pending_roles;

ALTER TABLE interrupt_tickets
    DROP COLUMN IF EXISTS routing_policy,
    DROP COLUMN IF EXISTS assigned_actor_ids,
    DROP COLUMN IF EXISTS assigned_role_ids,
    DROP COLUMN IF EXISTS resolved_by,
    DROP COLUMN IF EXISTS expires_at,
    DROP COLUMN IF EXISTS initiator_id,
    DROP COLUMN IF EXISTS approval_mode,
    DROP COLUMN IF EXISTS required_actor_ids,
    DROP COLUMN IF EXISTS timeout_action,
    DROP COLUMN IF EXISTS escalation_policy,
    DROP COLUMN IF EXISTS summary_for_initiator;

ALTER TABLE interrupt_tickets
    ADD CONSTRAINT ck_interrupt_tickets_status CHECK (
        status::text = ANY (
            ARRAY[
                'PENDING'::character varying,
                'APPROVED'::character varying,
                'EDITED_APPROVED'::character varying,
                'REJECTED'::character varying,
                'CANCELLED'::character varying
            ]::text[]
        )
    );

CREATE INDEX IF NOT EXISTS ix_interrupt_tickets_thread_status
    ON interrupt_tickets USING btree (thread_id, status);

ALTER TABLE tool_effect_ledger
    DROP COLUMN IF EXISTS worker_id;
