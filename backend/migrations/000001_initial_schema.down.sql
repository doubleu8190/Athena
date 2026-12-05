
-- Running downgrade 0001_initial_schema -> 

ALTER TABLE execution_messages DROP CONSTRAINT fk_execution_messages_run_session;

ALTER TABLE conversation_messages DROP CONSTRAINT fk_conversation_messages_run_session;

ALTER TABLE skills DROP CONSTRAINT fk_skills_current_version;

DROP TABLE skill_executions;

DROP TABLE session_files;

DROP TABLE session_context_summaries;

DROP TABLE run_tool_calls;

DROP TABLE run_input_requests;

DROP TABLE run_events;

DROP TABLE runs;

DROP TABLE run_requests;

DROP TABLE execution_messages;

DROP TABLE conversation_messages;

DROP TABLE sessions;

DROP TABLE project_knowledge_bases;

DROP TABLE knowledge_requests;

DROP TABLE knowledge_jobs;

DROP TABLE knowledge_chunks;

DROP TABLE knowledge_document_versions;

DROP TABLE knowledge_documents;

DROP TABLE knowledge_sources;

DROP TABLE knowledge_bases;

DROP TABLE projects;

DROP TABLE skill_versions;

DROP TABLE skills;

DROP TABLE subagents;

DROP TABLE mcp_tools;

DROP TABLE mcp_servers;

DROP TABLE system_prompt_settings;

DROP TABLE llm_current_compression_policy;

DROP TABLE llm_compression_policy_versions;

DROP TABLE llm_default_model_profile;

DROP TABLE user_memories;

DROP TABLE user_work_profiles;

DROP TABLE user_departments;

DROP TABLE dept_admin_scopes;

DROP TABLE auth_sessions;

DROP TABLE users;

DROP TABLE system_prompt_versions;

DROP TABLE resource_visibility_grants;

DROP TABLE llm_model_profile_versions;

DROP TABLE departments;



