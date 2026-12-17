UPDATE mcp_tools
SET approval_summary_template = NULL
WHERE approval_summary_template IS NOT NULL;
