-- 为 mcp_tools 新增结果字段中文白名单映射列，默认空对象确保向后兼容。
ALTER TABLE mcp_tools
    ADD COLUMN result_labels_json JSONB NOT NULL DEFAULT '{}'::jsonb;
