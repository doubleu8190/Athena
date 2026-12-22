ALTER TABLE run_input_requests
    ADD COLUMN protocol_tool_call_id VARCHAR(256),
    ADD COLUMN options_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN allow_multiple BOOLEAN NOT NULL DEFAULT FALSE;
