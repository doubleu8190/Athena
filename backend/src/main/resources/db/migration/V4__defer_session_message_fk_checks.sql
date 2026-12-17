-- 会话清理在同一事务内先删消息再删 runs；RESTRICT 约束无法延迟，改为 NO ACTION 以支持提交时校验。
ALTER TABLE conversation_messages
    DROP CONSTRAINT fk_conversation_messages_run_session;
ALTER TABLE conversation_messages
    ADD CONSTRAINT fk_conversation_messages_run_session
    FOREIGN KEY (run_id, session_id)
    REFERENCES runs (id, session_id)
    ON DELETE NO ACTION
    DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE runs
    DROP CONSTRAINT fk_runs_trigger_message_session;
ALTER TABLE runs
    ADD CONSTRAINT fk_runs_trigger_message_session
    FOREIGN KEY (trigger_message_id, session_id)
    REFERENCES conversation_messages (id, session_id)
    ON DELETE NO ACTION
    DEFERRABLE INITIALLY DEFERRED;
