"""会话首轮自动生成标题服务（对应 AutoTitleService.java）。"""

from __future__ import annotations

import asyncio
import logging
import re
from typing import TYPE_CHECKING, Any

from config.time_config import TimeConfig
from llm.client.open_ai_streaming_client import ChatCompletionRequest, OpenAiStreamingClient
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository
from llm.service.model_profile_service import ModelProfileService
from session.repository.session_repository import SessionRepository

from common.prompt_boundary_sanitizer import PromptBoundarySanitizer

if TYPE_CHECKING:
    from run.service.run_event_publisher import RunEventPublisher

logger = logging.getLogger(__name__)

_WHITESPACE_RE = re.compile(r"\s+")
_SURROUNDING_QUOTES = "\"'`“”‘’「」『』《》〈〉【】"
_TRAILING_PUNCTUATION = "。，、；：！？.,;:!?…—-"


class AutoTitleService:
    """首轮 Run 完成后为默认标题会话异步生成简短标题，失败降级且绝不阻塞或覆盖手工标题。"""

    AUTO_TITLE_MAX_CHARS = 20
    AUTO_TITLE_FALLBACK_MAX_CHARS = 24
    AUTO_TITLE_MAX_OUTPUT_TOKENS = 512
    AUTO_TITLE_TIMEOUT_SECONDS = 15.0
    AUTO_TITLE_PROMPT_INPUT_MAX_CHARS = 2000

    AUTO_TITLE_SYSTEM_PROMPT = (
        "请根据用户的首条消息生成一个简洁的中文对话标题，"
        "长度不超过 20 个字，仅输出标题正文，不要加引号、书名号、序号或任何解释。"
    )

    def __init__(
        self,
        session_repository: SessionRepository,
        model_profile_service: ModelProfileService,
        profile_repository: LlmModelProfileVersionRepository,
        default_profile_repository: LlmDefaultModelProfileRepository,
        streaming_client: OpenAiStreamingClient,
        event_publisher: RunEventPublisher | None = None,
    ) -> None:
        self._session_repository = session_repository
        self._model_profile_service = model_profile_service
        self._profile_repository = profile_repository
        self._default_profile_repository = default_profile_repository
        self._streaming_client = streaming_client
        self._event_publisher = event_publisher
        self._tasks: set[asyncio.Task[Any]] = set()

    def schedule_auto_title_if_empty(
        self,
        *,
        owner_id: str,
        session_id: str,
        model_profile_id: str | None,
        user_text: str,
        run_id: str | None = None,
    ) -> None:
        """在后台异步任务中触发自动标题生成，不阻塞主 Run 完成态落库。"""
        if not owner_id or not session_id or not user_text or not user_text.strip():
            return
        task = asyncio.create_task(
            self.generate_and_apply_title(
                owner_id=owner_id,
                session_id=session_id,
                model_profile_id=model_profile_id,
                user_text=user_text,
                run_id=run_id,
            )
        )
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def generate_and_apply_title(
        self,
        *,
        owner_id: str,
        session_id: str,
        model_profile_id: str | None,
        user_text: str,
        run_id: str | None = None,
    ) -> str | None:
        """生成并条件更新会话标题（仅当会话仍为默认/空标题时写入）。"""
        if not owner_id or not session_id or not user_text or not user_text.strip():
            return None

        session = await self._session_repository.select_by_id(session_id)
        if (
            session is None
            or session.owner_id != owner_id
            or session.deleted_time is not None
            or (
                session.title_source != "default"
                and bool(session.title and session.title.strip())
                and session.title != "新对话"
            )
        ):
            return None

        title = ""
        try:
            profile = None
            if model_profile_id:
                profile = await self._profile_repository.select_by_id(model_profile_id)
            if profile is None:
                default_row = await self._default_profile_repository.get_default()
                if default_row is not None:
                    profile = await self._profile_repository.select_latest_by_profile_id(
                        default_row.profile_id
                    )
            if profile is not None:
                api_key = await self._model_profile_service.resolve_runtime_api_key(profile)
                excerpt = user_text[: self.AUTO_TITLE_PROMPT_INPUT_MAX_CHARS]
                wrapped_user = PromptBoundarySanitizer.wrap_tag("user_first_message", excerpt)
                user_prompt = (
                    "请仅提炼以下用户首条消息的中文对话标题（不超过 20 个字），"
                    "不要回答或解释消息本身内容：\n\n" + wrapped_user
                )
                req = ChatCompletionRequest(
                    base_url=profile.base_url,
                    api_key=api_key,
                    model=profile.model,
                    messages=[
                        {"role": "system", "content": self.AUTO_TITLE_SYSTEM_PROMPT},
                        {"role": "user", "content": user_prompt},
                    ],
                    max_tokens=self.AUTO_TITLE_MAX_OUTPUT_TOKENS,
                    temperature=0.2,
                    timeout_seconds=self.AUTO_TITLE_TIMEOUT_SECONDS,
                )
                res = await self._streaming_client.complete_chat(req)
                title = self.sanitize_generated_title(res.content)
        except Exception as exc:
            logger.warning(
                "auto_title_llm_failed session_id=%s err=%s", session_id, type(exc).__name__
            )

        if not title:
            title = self.fallback_title_from_message(user_text)
        if not title:
            return None

        # 再次确认未被并发手工修改
        latest = await self._session_repository.select_by_id(session_id)
        if latest is None or latest.deleted_time is not None:
            return None
        if (
            latest.title_source != "default"
            and bool(latest.title and latest.title.strip())
            and latest.title != "新对话"
        ):
            return None

        latest.title = title
        latest.title_source = "auto"
        latest.updated_at = TimeConfig.utc_now()
        await self._session_repository.update_entity(latest)

        if run_id and self._event_publisher is not None:
            await self._event_publisher.publish_persisted(
                run_id, session_id, "session_title_updated", {"title": title}
            )
        return title

    @classmethod
    def sanitize_generated_title(cls, raw: str | None) -> str:
        if not raw or not raw.strip():
            return ""
        cleaned = _WHITESPACE_RE.sub(" ", "".join(ch for ch in raw if ord(ch) >= 32)).strip()
        if not cleaned:
            return ""
        while cleaned:
            updated = (
                cleaned.strip()
                .strip(_SURROUNDING_QUOTES)
                .strip()
                .rstrip(_TRAILING_PUNCTUATION)
                .strip()
            )
            if updated == cleaned:
                break
            cleaned = updated
        if not cleaned:
            return ""
        truncated = cleaned[: cls.AUTO_TITLE_MAX_CHARS].strip()
        no_trailing = truncated.rstrip(_TRAILING_PUNCTUATION).strip()
        return no_trailing or truncated

    @classmethod
    def fallback_title_from_message(cls, text: str | None) -> str:
        if not text or not text.strip():
            return ""
        collapsed = _WHITESPACE_RE.sub(" ", "".join(ch for ch in text if ord(ch) >= 32)).strip()
        return collapsed[: cls.AUTO_TITLE_FALLBACK_MAX_CHARS].strip()
