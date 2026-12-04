ALTER TABLE run_tool_calls
    ADD COLUMN IF NOT EXISTS approved_payload_sha256 VARCHAR(64);
