ALTER TABLE mcp_tools
    ADD COLUMN output_schema JSONB NOT NULL DEFAULT '{"type":"object"}'::jsonb;

ALTER TABLE mcp_tools
    ALTER COLUMN output_schema DROP DEFAULT;
