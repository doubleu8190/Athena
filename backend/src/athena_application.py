"""Athena Python 单进程一体化应用装配入口（对应 com.athena.AthenaApplication）。"""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from access.mapper.resource_visibility_grant_mapper import ResourceVisibilityGrantMapper
from access.service.access_policy_service import AccessPolicyService
from auth.controller.auth_controller import build_auth_router
from auth.mapper.auth_session_mapper import AuthSessionMapper
from auth.service.auth_service import AuthService
from auth.service.login_rate_limiter import LoginRateLimiter
from auth.service.oauth_state_store import OAuthStateStore
from config.athena_guardrail_validator import AthenaGuardrailValidator
from config.athena_properties import AthenaProperties
from config.database import DatabaseManager
from config.redis_pub_sub_config import RedisPubSubConfig
from fastapi import FastAPI
from file.controller.session_file_controller import build_session_file_router
from file.mapper.session_file_mapper import SessionFileMapper
from file.service.session_file_service import SessionFileService
from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.client.remote_rerank_client import RemoteRerankClient
from knowledge.controller.knowledge_controller import build_knowledge_router
from knowledge.controller.project_knowledge_controller import build_project_knowledge_router
from knowledge.mapper.knowledge_base_mapper import KnowledgeBaseMapper
from knowledge.mapper.knowledge_chunk_mapper import KnowledgeChunkMapper
from knowledge.mapper.knowledge_document_mapper import KnowledgeDocumentMapper
from knowledge.mapper.knowledge_document_version_mapper import KnowledgeDocumentVersionMapper
from knowledge.mapper.knowledge_job_mapper import KnowledgeJobMapper
from knowledge.mapper.knowledge_source_mapper import KnowledgeSourceMapper
from knowledge.mapper.project_knowledge_base_mapper import ProjectKnowledgeBaseMapper
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.pipeline.document_parser_service import DocumentParserService
from knowledge.service.knowledge_document_service import KnowledgeDocumentService
from knowledge.service.knowledge_search_service import KnowledgeSearchService
from knowledge.service.knowledge_service import KnowledgeService
from knowledge.worker.knowledge_search_hook_impl import KnowledgeSearchHookImpl
from knowledge.worker.knowledge_worker_scheduler import KnowledgeWorkerScheduler
from llm.client.open_ai_streaming_client import OpenAiStreamingClient
from llm.client.token_counter import TokenCounter
from llm.controller.llm_controller import build_llm_router
from llm.mapper.llm_compression_policy_version_mapper import LlmCompressionPolicyVersionMapper
from llm.mapper.llm_current_compression_policy_mapper import LlmCurrentCompressionPolicyMapper
from llm.mapper.llm_default_model_profile_mapper import LlmDefaultModelProfileMapper
from llm.mapper.llm_model_profile_version_mapper import LlmModelProfileVersionMapper
from llm.service.model_profile_service import ModelProfileService
from mcp.client.mcp_transport_client import McpTransportClient
from mcp.controller.mcp_controller import build_mcp_router
from mcp.mapper.mcp_server_mapper import McpServerMapper
from mcp.mapper.mcp_tool_mapper import McpToolMapper
from mcp.service.mcp_service import McpService
from message.controller.message_controller import build_message_router
from message.mapper.conversation_message_mapper import ConversationMessageMapper
from message.mapper.execution_message_mapper import ExecutionMessageMapper
from message.service.execution_message_writer import ExecutionMessageWriter
from message.service.message_service import MessageService
from org.client.feishu_client import FeishuClient
from org.controller.org_controller import build_org_router
from org.mapper.department_mapper import DepartmentMapper
from org.mapper.dept_admin_scope_mapper import DeptAdminScopeMapper
from org.mapper.user_department_mapper import UserDepartmentMapper
from org.mapper.user_mapper import UserMapper
from org.service.mock_org_seeder import MockOrgSeeder
from org.service.org_service import OrgService
from preference.controller.preference_controller import build_preference_router
from preference.mapper.user_memory_mapper import UserMemoryMapper
from preference.mapper.user_work_profile_mapper import UserWorkProfileMapper
from preference.service.preference_service import PreferenceService
from project.controller.project_controller import build_project_router
from project.mapper.project_mapper import ProjectMapper
from project.service.project_service import ProjectService
from run.controller.run_controller import build_run_router
from run.mapper.run_mapper import (
    RunEventMapper,
    RunInputRequestMapper,
    RunMapper,
    RunReasoningMapper,
    RunRequestMapper,
    RunToolCallMapper,
    SessionContextSummaryMapper,
)
from run.service.auto_title_service import AutoTitleService
from run.service.run_event_publisher import RunEventPublisher
from run.service.run_reasoning_service import RunReasoningService
from run.service.run_service import RunService
from run.service.run_stream_service import RunStreamService
from run.service.subagent_projection_service import SubagentProjectionService
from run.service.tool_call_projection_helper import ToolCallProjectionHelper
from run.worker.run_context_assembler import RunContextAssembler
from run.worker.run_executor import RunExecutor, RunWorkerScheduler
from run.worker.subagent_run_coordinator import SubagentRunCoordinator
from sandbox.delegating_sandbox_execution_client import DelegatingSandboxExecutionClient
from sandbox.local_process_sandbox_client import LocalProcessSandboxClient
from sandbox.remote_http_sandbox_client import RemoteHttpSandboxClient
from sandbox.sandbox_tool_executor import SandboxToolExecutor
from sandbox.sandbox_workspace_service import SandboxWorkspaceService
from security.crypto.argon2_password_hasher import Argon2PasswordHasher
from security.crypto.secret_cipher import SecretCipher
from security.filter.auth_precheck_filter import AuthPrecheckMiddleware
from security.filter.origin_validator import OriginValidator
from security.filter.upload_admission_filter import UploadAdmissionMiddleware
from session.controller.session_controller import build_session_router
from session.mapper.session_mapper import SessionMapper
from session.service.session_service import SessionService
from skill.controller.skill_controller import build_skill_router
from skill.mapper.skill_execution_mapper import SkillExecutionMapper
from skill.mapper.skill_mapper import SkillMapper
from skill.mapper.skill_version_mapper import SkillVersionMapper
from skill.runtime.skill_script_executor import SkillScriptExecutor
from skill.service.personal_skill_service import PersonalSkillService
from skill.service.skill_service import SkillService
from storage.object_storage_service import ObjectStorageService
from subagent.controller.subagent_controller import build_subagent_router
from subagent.mapper.subagent_mapper import SubagentMapper
from subagent.service.subagent_service import SubagentService
from systemprompt.controller.system_prompt_controller import build_system_prompt_router
from systemprompt.mapper.system_prompt_setting_mapper import SystemPromptSettingMapper
from systemprompt.mapper.system_prompt_version_mapper import SystemPromptVersionMapper
from systemprompt.service.system_prompt_service import SystemPromptService
from tool.controller.tool_controller import build_tool_router
from tool.runtime.athena_tool_execution_bridge import AthenaToolExecutionBridge
from tool.runtime.builtin_tool_executor import BuiltinToolExecutor
from tool.runtime.mcp_identity_argument_binder import McpIdentityArgumentBinder
from tool.service.tool_governance_service import ToolGovernanceService
from web.global_exception_handler import register_exception_handlers
from web.health_controller import router as health_router


def create_app(
    properties: AthenaProperties | None = None,
    *,
    start_workers: bool = True,
) -> FastAPI:
    """装配全部 24 个业务包并构建单进程一体化 FastAPI 应用。"""
    props = properties or AthenaProperties.from_environment()
    AthenaGuardrailValidator(props).validate()

    db = DatabaseManager(props.database)
    sessions = db.session_factory
    redis_client = RedisPubSubConfig.create_client(props.redis.url)
    storage = ObjectStorageService(props)
    password_hasher = Argon2PasswordHasher()
    secret_cipher = (
        SecretCipher.from_encoded_key(props.mcp.secret_key, props.mcp.secret_key_version)
        if props.mcp.secret_key.strip()
        else None
    )

    # 1. Org / Auth / Access
    dept_mapper = DepartmentMapper(sessions)
    user_mapper = UserMapper(sessions)
    user_dept_mapper = UserDepartmentMapper(sessions)
    dept_admin_mapper = DeptAdminScopeMapper(sessions)
    grant_mapper = ResourceVisibilityGrantMapper(sessions)
    access_policy = AccessPolicyService(
        user_mapper, dept_mapper, user_dept_mapper, dept_admin_mapper, grant_mapper
    )
    feishu_client = FeishuClient(props)
    org_service = OrgService(
        dept_mapper, user_mapper, user_dept_mapper, dept_admin_mapper, feishu_client
    )
    mock_seeder = MockOrgSeeder(
        props, dept_mapper, user_mapper, user_dept_mapper, dept_admin_mapper, password_hasher
    )
    auth_service = AuthService(
        props,
        user_mapper,
        AuthSessionMapper(sessions),
        password_hasher,
        LoginRateLimiter(redis_client),
        OAuthStateStore(redis_client),
        feishu_client,
        user_department_mapper=user_dept_mapper,
        department_mapper=dept_mapper,
        dept_admin_scope_mapper=dept_admin_mapper,
    )

    # 2. Project / Session / Message / Preference / SystemPrompt
    project_mapper = ProjectMapper(sessions)
    project_service = ProjectService(project_mapper)
    session_mapper = SessionMapper(sessions)
    session_service = SessionService(session_mapper, project_mapper)
    conv_msg_mapper = ConversationMessageMapper(sessions)
    reasoning_mapper = RunReasoningMapper(sessions)
    message_service = MessageService(session_mapper, conv_msg_mapper, reasoning_mapper)
    preference_service = PreferenceService(
        UserWorkProfileMapper(sessions), UserMemoryMapper(sessions)
    )
    system_prompt_service = SystemPromptService(
        SystemPromptSettingMapper(sessions), SystemPromptVersionMapper(sessions)
    )

    # 3. File / Knowledge / LLM / MCP / Skill / Subagent
    session_file_service = SessionFileService(SessionFileMapper(sessions), session_mapper, storage)
    token_counter = TokenCounter()
    embedding_client = RemoteEmbeddingClient(props)
    rerank_client = RemoteRerankClient(props)
    tokenizer = ChineseTokenizer()
    knowledge_service = KnowledgeService(
        KnowledgeBaseMapper(sessions), ProjectKnowledgeBaseMapper(sessions), access_policy
    )
    kb_doc_mapper = KnowledgeDocumentMapper(sessions)
    kb_ver_mapper = KnowledgeDocumentVersionMapper(sessions)
    kb_src_mapper = KnowledgeSourceMapper(sessions)
    kb_job_mapper = KnowledgeJobMapper(sessions)
    kb_chunk_mapper = KnowledgeChunkMapper(sessions)
    knowledge_doc_service = KnowledgeDocumentService(
        knowledge_service,
        kb_doc_mapper,
        kb_ver_mapper,
        kb_src_mapper,
        kb_job_mapper,
        embedding_client,
        storage,
    )
    knowledge_search_service = KnowledgeSearchService(
        knowledge_service,
        kb_chunk_mapper,
        tokenizer,
        embedding_client,
        rerank_client,
        token_counter,
        props,
    )
    knowledge_worker = KnowledgeWorkerScheduler(
        kb_job_mapper,
        kb_doc_mapper,
        kb_ver_mapper,
        kb_src_mapper,
        kb_chunk_mapper,
        DocumentParserService(),
        tokenizer,
        embedding_client,
        token_counter,
        storage,
    )

    llm_profile_mapper = LlmModelProfileVersionMapper(sessions)
    llm_default_mapper = LlmDefaultModelProfileMapper(sessions)
    llm_compression_version_mapper = LlmCompressionPolicyVersionMapper(sessions)
    llm_compression_current_mapper = LlmCurrentCompressionPolicyMapper(sessions)
    model_profile_service = ModelProfileService(
        llm_profile_mapper,
        llm_default_mapper,
        llm_compression_version_mapper,
        llm_compression_current_mapper,
        secret_cipher,
    )
    mcp_server_mapper = McpServerMapper(sessions)
    mcp_tool_mapper = McpToolMapper(sessions)
    mcp_transport_client = McpTransportClient()
    mcp_service = McpService(
        mcp_server_mapper, mcp_tool_mapper, access_policy, secret_cipher, mcp_transport_client
    )
    skill_version_mapper = SkillVersionMapper(sessions)
    skill_execution_mapper = SkillExecutionMapper(sessions)
    skill_service = SkillService(
        SkillMapper(sessions),
        skill_version_mapper,
        access_policy,
        skill_execution_mapper,
        storage,
    )
    personal_skill_service = PersonalSkillService(skill_service)

    # 4. Sandbox / Tool / Subagent / Run
    sandbox_client = DelegatingSandboxExecutionClient(
        props, RemoteHttpSandboxClient(props), LocalProcessSandboxClient()
    )
    sandbox_workspace = SandboxWorkspaceService(session_file_service, props)
    sandbox_tool_executor = SandboxToolExecutor(props, sandbox_client, sandbox_workspace)
    skill_script_executor = SkillScriptExecutor(
        skill_version_mapper,
        skill_execution_mapper,
        storage,
        sandbox_client,
        sandbox_workspace,
    )
    identity_binder = McpIdentityArgumentBinder(user_mapper, props)
    builtin_executor = BuiltinToolExecutor(
        knowledge_hook=KnowledgeSearchHookImpl(knowledge_search_service),
        preference_service=preference_service,
        session_file_service=session_file_service,
        skill_script_executor=skill_script_executor,
        sandbox_tool_executor=sandbox_tool_executor,
    )
    subagent_mapper = SubagentMapper(sessions)
    tool_bridge = AthenaToolExecutionBridge(
        builtin_executor,
        mcp_service,
        mcp_server_mapper,
        mcp_tool_mapper,
        mcp_transport_client,
        identity_binder,
        access_policy_service=access_policy,
        subagent_mapper=subagent_mapper,
        properties=props,
    )
    tool_governance_service = ToolGovernanceService(
        mcp_service, identity_binder, sandbox_tool_executor, mcp_tool_mapper
    )
    subagent_service = SubagentService(
        subagent_mapper, access_policy, tool_governance_service
    )

    run_mapper = RunMapper(sessions)
    run_event_mapper = RunEventMapper(sessions)
    run_tool_call_mapper = RunToolCallMapper(sessions)
    run_input_request_mapper = RunInputRequestMapper(sessions)
    run_event_publisher = RunEventPublisher(run_event_mapper, redis_client)
    run_reasoning_service = RunReasoningService(
        run_mapper, reasoning_mapper, session_mapper, run_event_publisher
    )
    run_service = RunService(
        run_mapper,
        RunRequestMapper(sessions),
        run_event_mapper,
        run_tool_call_mapper,
        run_input_request_mapper,
        reasoning_mapper,
        session_mapper,
        conv_msg_mapper,
        profile_mapper=llm_profile_mapper,
        default_profile_mapper=llm_default_mapper,
        system_prompt_service=system_prompt_service,
    )
    subagent_projection_service = SubagentProjectionService(
        run_mapper,
        input_request_mapper=run_input_request_mapper,
        tool_call_mapper=run_tool_call_mapper,
    )
    run_stream_service = RunStreamService(
        run_mapper,
        redis_client,
        run_event_mapper=run_event_mapper,
        conversation_message_mapper=conv_msg_mapper,
        subagent_projection_service=subagent_projection_service,
    )
    streaming_client = OpenAiStreamingClient()
    auto_title_service = AutoTitleService(
        session_mapper,
        model_profile_service,
        llm_profile_mapper,
        llm_default_mapper,
        streaming_client,
        event_publisher=run_event_publisher,
    )
    subagent_coordinator = SubagentRunCoordinator(
        run_mapper,
        subagent_mapper,
        conv_msg_mapper,
        access_policy,
        run_event_publisher,
        subagent_projection_service,
    )
    projection_helper = ToolCallProjectionHelper(identity_binder=identity_binder)
    run_executor = RunExecutor(
        run_mapper,
        session_mapper,
        conv_msg_mapper,
        RunContextAssembler(
            system_prompt_service,
            project_mapper,
            user_mapper,
            preference_service,
            conv_msg_mapper,
            SessionContextSummaryMapper(sessions),
            compression_policy_mapper=llm_compression_current_mapper,
            compression_version_mapper=llm_compression_version_mapper,
            streaming_client=streaming_client,
            model_profile_service=model_profile_service,
            profile_mapper=llm_profile_mapper,
            default_profile_mapper=llm_default_mapper,
            tool_call_mapper=run_tool_call_mapper,
            input_request_mapper=run_input_request_mapper,
            token_counter=token_counter,
        ),
        streaming_client,
        model_profile_service,
        llm_profile_mapper,
        llm_default_mapper,
        run_event_publisher,
        run_reasoning_service,
        tool_bridge=tool_bridge,
        tool_call_mapper=run_tool_call_mapper,
        input_request_mapper=run_input_request_mapper,
        subagent_coordinator=subagent_coordinator,
        auto_title_service=auto_title_service,
        projection_helper=projection_helper,
        execution_message_writer=ExecutionMessageWriter(ExecutionMessageMapper(sessions)),
        async_subagent_dispatch=True,
        max_llm_requests=props.workers.run.max_llm_requests
        if hasattr(props.workers.run, "max_llm_requests")
        else 12,
    )
    run_worker = RunWorkerScheduler(props, run_mapper, run_executor)

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        await mock_seeder.seed_if_enabled()
        if start_workers:
            run_worker.start()
            if props.workers.knowledge.enabled:
                knowledge_worker.start()
        try:
            yield
        finally:
            await run_worker.stop()
            await knowledge_worker.stop()
            if redis_client is not None:
                await redis_client.aclose()
            await db.aclose()

    app = FastAPI(title="Athena Enterprise Agent Platform (Python)", lifespan=lifespan)
    register_exception_handlers(app)
    app.add_middleware(UploadAdmissionMiddleware)
    app.add_middleware(
        AuthPrecheckMiddleware,
        authenticator=auth_service,
        origin_validator=OriginValidator(props.public_origin),
    )

    app.include_router(health_router)
    app.include_router(build_auth_router(auth_service, props))
    app.include_router(build_org_router(org_service))
    app.include_router(build_project_router(project_service))
    app.include_router(build_session_router(session_service))
    app.include_router(build_message_router(message_service))
    app.include_router(build_preference_router(preference_service))
    app.include_router(build_system_prompt_router(system_prompt_service))
    app.include_router(build_session_file_router(session_file_service))
    app.include_router(
        build_knowledge_router(knowledge_service, knowledge_doc_service, knowledge_search_service)
    )
    app.include_router(build_project_knowledge_router(knowledge_service))
    app.include_router(build_llm_router(model_profile_service))
    app.include_router(build_mcp_router(mcp_service))
    app.include_router(build_skill_router(skill_service, personal_skill_service))
    app.include_router(build_subagent_router(subagent_service))
    app.include_router(build_tool_router(tool_governance_service))
    app.include_router(build_run_router(run_service, run_reasoning_service, run_stream_service))
    app.state.tool_bridge = tool_bridge
    return app


app = create_app(start_workers=False)
