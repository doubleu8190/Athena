ALTER TABLE conversation_messages_view
    DROP CONSTRAINT IF EXISTS ck_conv_msg_view_status;

ALTER TABLE conversation_messages_view
    ADD CONSTRAINT ck_conv_msg_view_status
        CHECK (status IN ('STREAMING', 'PENDING', 'COMPLETED', 'FAILED', 'CANCELLED'));
