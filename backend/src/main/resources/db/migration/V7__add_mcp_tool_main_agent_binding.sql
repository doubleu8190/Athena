ALTER TABLE mcp_tools
    ADD COLUMN IF NOT EXISTS bound_to_main_agent BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS ix_mcp_tools_server_bound_main_agent
    ON mcp_tools (server_id)
    WHERE bound_to_main_agent = TRUE;
