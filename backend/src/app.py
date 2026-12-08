"""Athena Python 单进程一体化应用装配入口（对应 com.athena.AthenaApplication）。"""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from access.repository.resource_visibility_grant_repository import ResourceVisibilityGrantRepository
from access.service.access_policy_service import AccessPolicyService
from auth.api.auth_api import build_auth_router
from auth.repository.auth_session_repository import AuthSessionRepository
from auth.service.auth_service import AuthService
from auth.service.login_rate_limiter import LoginRateLimiter
from auth.service.oauth_state_store import OAuthStateStore
from config.athena_guardrail_validator import AthenaGuardrailValidator
from config.athena_properties import AthenaProperties
from config.database import DatabaseManager
from config.redis_pub_sub_config import RedisPubSubConfig
from fastapi import FastAPI
from file.api.session_file_api import build_session_file_router
from file.repository.session_file_repository import SessionFileRepository
from file.service.session_file_service import SessionFileService
from knowledge.api.knowledge_api import build_knowledge_router
from knowledge.api.project_knowledge_api import build_project_knowledge_router
from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.client.remote_ocr_client import RemoteOcrClient
from knowledge.client.remote_rerank_client import RemoteRerankClient
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.pipeline.document_parser_service import DocumentParserService
from knowledge.repository.knowledge_base_repository import KnowledgeBaseRepository
from knowledge.repository.knowledge_chunk_repository import KnowledgeChunkRepository
from knowledge.repository.knowledge_document_repository import KnowledgeDocumentRepository
from knowledge.repository.knowledge_document_version_repository import (
    KnowledgeDocumentVersionRepository,
)
from knowledge.repository.knowledge_job_repository import KnowledgeJobRepository
from knowledge.repository.knowledge_source_repository import KnowledgeSourceRepository
from knowledge.repository.project_knowledge_base_repository import ProjectKnowledgeBaseRepository
from knowledge.service.knowledge_document_service import KnowledgeDocumentService
from knowledge.service.knowledge_search_service import KnowledgeSearchService
from knowledge.service.knowledge_service import KnowledgeService
from knowledge.worker.knowledge_search_hook_impl import KnowledgeSearchHookImpl
from knowledge.worker.knowledge_worker_scheduler import KnowledgeWorkerScheduler
from llm.api.llm_api import build_llm_router
from llm.client.open_ai_streaming_client import OpenAiStreamingClient
from llm.client.token_counter import TokenCounter
from llm.repository.llm_compression_policy_version_repository import (
    LlmCompressionPolicyVersionRepository,
)
from llm.repository.llm_current_compression_policy_repository import (
    LlmCurrentCompressionPolicyRepository,
)
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository
from llm.service.model_profile_service import ModelProfileService
from mcp.api.mcp_api import build_mcp_router
from mcp.client.mcp_transport_client import McpTransportClient
from mcp.repository.mcp_server_repository import McpServerRepository
from mcp.repository.mcp_tool_repository import McpToolRepository
from mcp.service.mcp_service import McpService
from message.api.message_api import build_message_router
from message.repository.conversation_message_repository import ConversationMessageRepository
from message.repository.execution_message_repository import ExecutionMessageRepository
from message.service.execution_message_writer import ExecutionMessageWriter
from message.service.message_service import MessageService
from org.api.org_api import build_org_router
from org.client.feishu_client import FeishuClient
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository
from org.service.mock_org_seeder import MockOrgSeeder
from org.service.org_service import OrgService
from preference.api.preference_api import build_preference_router
from preference.repository.user_memory_repository import UserMemoryRepository
from preference.repository.user_work_profile_repository import UserWorkProfileRepository
from preference.service.preference_service import PreferenceService
from project.api.project_api import build_project_router
from project.repository.project_repository import ProjectRepository
from project.service.project_service import ProjectService
from run.api.run_api import build_run_router
from run.repository.run_repository import (
    RunEventRepository,
    RunInputRequestRepository,
    RunReasoningRepository,
    RunRepository,
    RunRequestRepository,
    RunToolCallRepository,
    SessionContextSummaryRepository,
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
from session.api.session_api import build_session_router
from session.repository.session_repository import SessionRepository
from session.service.session_service import SessionService
from skill.api.skill_api import build_skill_router
from skill.repository.skill_execution_repository import SkillExecutionRepository
from skill.repository.skill_repository import SkillRepository
from skill.repository.skill_version_repository import SkillVersionRepository
from skill.runtime.skill_script_executor import SkillScriptExecutor
from skill.service.personal_skill_service import PersonalSkillService
from skill.service.skill_service import SkillService
from storage.object_storage_service import ObjectStorageService
from subagent.api.subagent_api import build_subagent_router
from subagent.repository.subagent_repository import SubagentRepository
from subagent.service.subagent_service import SubagentService
from systemprompt.api.system_prompt_api import build_system_prompt_router
from systemprompt.repository.system_prompt_setting_repository import SystemPromptSettingRepository
from systemprompt.repository.system_prompt_version_repository import SystemPromptVersionRepository
from systemprompt.service.system_prompt_service import SystemPromptService
from tool.api.tool_api import build_tool_router
from tool.runtime.athena_tool_execution_bridge import AthenaToolExecutionBridge
from tool.runtime.builtin_tool_executor import BuiltinToolExecutor
from tool.runtime.mcp_identity_argument_binder import McpIdentityArgumentBinder
from tool.service.tool_governance_service import ToolGovernanceService
from web.global_exception_handler import register_exception_handlers
from web.health_api import router as health_router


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
    dept_repository = DepartmentRepository(sessions)
    user_repository = UserRepository(sessions)
    user_dept_repository = UserDepartmentRepository(sessions)
    dept_admin_repository = DeptAdminScopeRepository(sessions)
    grant_repository = ResourceVisibilityGrantRepository(sessions)
    access_policy = AccessPolicyService(
        user_repository, dept_repository, user_dept_repository, dept_admin_repository, grant_repository
    )
    feishu_client = FeishuClient(props)
    org_service = OrgService(
        dept_repository, user_repository, user_dept_repository, dept_admin_repository, feishu_client
    )
    mock_seeder = MockOrgSeeder(
        props, dept_repository, user_repository, user_dept_repository, dept_admin_repository, password_hasher
    )
    auth_service = AuthService(
        props,
        user_repository,
        AuthSessionRepository(sessions),
        password_hasher,
        LoginRateLimiter(redis_client),
        OAuthStateStore(redis_client),
        feishu_client,
        user_department_repository=user_dept_repository,
        department_repository=dept_repository,
        dept_admin_scope_repository=dept_admin_repository,
    )

    # 2. Project / Session / Message / Preference / SystemPrompt
    project_repository = ProjectRepository(sessions)
    project_service = ProjectService(project_repository)
    session_repository = SessionRepository(sessions)
    session_service = SessionService(session_repository, project_repository)
    conv_msg_repository = ConversationMessageRepository(sessions)
    reasoning_repository = RunReasoningRepository(sessions)
    message_service = MessageService(session_repository, conv_msg_repository, reasoning_repository)
    preference_service = PreferenceService(
        UserWorkProfileRepository(sessions), UserMemoryRepository(sessions)
    )
    system_prompt_service = SystemPromptService(
        SystemPromptSettingRepository(sessions), SystemPromptVersionRepository(sessions)
    )

    # 3. File / Knowledge / LLM / MCP / Skill / Subagent
    ocr_client = RemoteOcrClient(props)
    document_parser = DocumentParserService(
        ocr_client=ocr_client,
        min_text_chars=props.ocr.min_text_chars,
    )
    session_file_service = SessionFileService(
        SessionFileRepository(sessions),
        session_repository,
        storage,
        document_parser=document_parser,
    )
    token_counter = TokenCounter()
    embedding_client = RemoteEmbeddingClient(props)
    rerank_client = RemoteRerankClient(props)
    tokenizer = ChineseTokenizer()
    knowledge_service = KnowledgeService(
        KnowledgeBaseRepository(sessions), ProjectKnowledgeBaseRepository(sessions), access_policy
    )
    kb_doc_repository = KnowledgeDocumentRepository(sessions)
    kb_ver_repository = KnowledgeDocumentVersionRepository(sessions)
    kb_src_repository = KnowledgeSourceRepository(sessions)
    kb_job_repository = KnowledgeJobRepository(sessions)
    kb_chunk_repository = KnowledgeChunkRepository(sessions)
    knowledge_doc_service = KnowledgeDocumentService(
        knowledge_service,
        kb_doc_repository,
        kb_ver_repository,
        kb_src_repository,
        kb_job_repository,
        embedding_client,
        storage,
    )
    knowledge_search_service = KnowledgeSearchService(
        knowledge_service,
        kb_chunk_repository,
        tokenizer,
        embedding_client,
        rerank_client,
        token_counter,
        props,
    )
    knowledge_worker = KnowledgeWorkerScheduler(
        kb_job_repository,
        kb_doc_repository,
        kb_ver_repository,
        kb_src_repository,
        kb_chunk_repository,
        document_parser,
        tokenizer,
        embedding_client,
        token_counter,
        storage,
    )

    llm_profile_repository = LlmModelProfileVersionRepository(sessions)
    llm_default_repository = LlmDefaultModelProfileRepository(sessions)
    llm_compression_version_repository = LlmCompressionPolicyVersionRepository(sessions)
    llm_compression_current_repository = LlmCurrentCompressionPolicyRepository(sessions)
    model_profile_service = ModelProfileService(
        llm_profile_repository,
        llm_default_repository,
        llm_compression_version_repository,
        llm_compression_current_repository,
        secret_cipher,
    )
    mcp_server_repository = McpServerRepository(sessions)
    mcp_tool_repository = McpToolRepository(sessions)
    mcp_transport_client = McpTransportClient()
    mcp_service = McpService(
        mcp_server_repository, mcp_tool_repository, access_policy, secret_cipher, mcp_transport_client
    )
    skill_version_repository = SkillVersionRepository(sessions)
    skill_execution_repository = SkillExecutionRepository(sessions)
    skill_service = SkillService(
        SkillRepository(sessions),
        skill_version_repository,
        access_policy,
        skill_execution_repository,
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
        skill_version_repository,
        skill_execution_repository,
        storage,
        sandbox_client,
        sandbox_workspace,
    )
    identity_binder = McpIdentityArgumentBinder(user_repository, props)
    builtin_executor = BuiltinToolExecutor(
        knowledge_hook=KnowledgeSearchHookImpl(knowledge_search_service),
        preference_service=preference_service,
        session_file_service=session_file_service,
        skill_script_executor=skill_script_executor,
        sandbox_tool_executor=sandbox_tool_executor,
    )
    subagent_repository = SubagentRepository(sessions)
    tool_bridge = AthenaToolExecutionBridge(
        builtin_executor,
        mcp_service,
        mcp_server_repository,
        mcp_tool_repository,
        mcp_transport_client,
        identity_binder,
        access_policy_service=access_policy,
        subagent_repository=subagent_repository,
        properties=props,
    )
    tool_governance_service = ToolGovernanceService(
        mcp_service, identity_binder, sandbox_tool_executor, mcp_tool_repository
    )
    subagent_service = SubagentService(
        subagent_repository, access_policy, tool_governance_service
    )

    run_repository = RunRepository(sessions)
    run_event_repository = RunEventRepository(sessions)
    run_tool_call_repository = RunToolCallRepository(sessions)
    run_input_request_repository = RunInputRequestRepository(sessions)
    run_event_publisher = RunEventPublisher(run_event_repository, redis_client)
    run_reasoning_service = RunReasoningService(
        run_repository, reasoning_repository, session_repository, run_event_publisher
    )
    projection_helper = ToolCallProjectionHelper(identity_binder=identity_binder)
    run_service = RunService(
        run_repository,
        RunRequestRepository(sessions),
        run_event_repository,
        run_tool_call_repository,
        run_input_request_repository,
        reasoning_repository,
        session_repository,
        conv_msg_repository,
        profile_repository=llm_profile_repository,
        default_profile_repository=llm_default_repository,
        system_prompt_service=system_prompt_service,
        projection_helper=projection_helper,
    )
    subagent_projection_service = SubagentProjectionService(
        run_repository,
        input_request_repository=run_input_request_repository,
        tool_call_repository=run_tool_call_repository,
    )
    run_stream_service = RunStreamService(
        run_repository,
        redis_client,
        run_event_repository=run_event_repository,
        conversation_message_repository=conv_msg_repository,
        subagent_projection_service=subagent_projection_service,
    )
    streaming_client = OpenAiStreamingClient()
    auto_title_service = AutoTitleService(
        session_repository,
        model_profile_service,
        llm_profile_repository,
        llm_default_repository,
        streaming_client,
        event_publisher=run_event_publisher,
    )
    subagent_coordinator = SubagentRunCoordinator(
        run_repository,
        subagent_repository,
        conv_msg_repository,
        access_policy,
        run_event_publisher,
        subagent_projection_service,
    )
    run_executor = RunExecutor(
        run_repository,
        session_repository,
        conv_msg_repository,
        RunContextAssembler(
            system_prompt_service,
            project_repository,
            user_repository,
            preference_service,
            conv_msg_repository,
            SessionContextSummaryRepository(sessions),
            compression_policy_repository=llm_compression_current_repository,
            compression_version_repository=llm_compression_version_repository,
            streaming_client=streaming_client,
            model_profile_service=model_profile_service,
            profile_repository=llm_profile_repository,
            default_profile_repository=llm_default_repository,
            tool_call_repository=run_tool_call_repository,
            input_request_repository=run_input_request_repository,
            token_counter=token_counter,
        ),
        streaming_client,
        model_profile_service,
        llm_profile_repository,
        llm_default_repository,
        run_event_publisher,
        run_reasoning_service,
        tool_bridge=tool_bridge,
        tool_call_repository=run_tool_call_repository,
        input_request_repository=run_input_request_repository,
        subagent_coordinator=subagent_coordinator,
        auto_title_service=auto_title_service,
        projection_helper=projection_helper,
        execution_message_writer=ExecutionMessageWriter(ExecutionMessageRepository(sessions)),
        async_subagent_dispatch=True,
        max_llm_requests=props.workers.run.max_llm_requests
        if hasattr(props.workers.run, "max_llm_requests")
        else 12,
    )
    run_worker = RunWorkerScheduler(props, run_repository, run_executor)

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
