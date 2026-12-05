"""提示词边界清洗与安全标签包裹工具（对应 com.athena.common.PromptBoundarySanitizer）。"""

from __future__ import annotations

import re
import unicodedata


class PromptBoundarySanitizer:
    """防止非系统数据中的伪造标签或换行注入突破上下文隔离边界。"""

    REFERENCE_CONTEXT_TAG = "athena_reference_context"
    PROJECT_INSTRUCTIONS_TAG = "project_instructions"
    USER_WORK_PROFILE_TAG = "user_work_profile"
    USER_EXPLICIT_MEMORIES_TAG = "user_explicit_memories"
    CONVERSATION_SUMMARY_TAG = "conversation_summary"
    TRANSCRIPT_TO_SUMMARIZE_TAG = "transcript_to_summarize"

    _RESERVED_BOUNDARY_TAGS = (
        REFERENCE_CONTEXT_TAG,
        PROJECT_INSTRUCTIONS_TAG,
        USER_WORK_PROFILE_TAG,
        USER_EXPLICIT_MEMORIES_TAG,
        CONVERSATION_SUMMARY_TAG,
        TRANSCRIPT_TO_SUMMARIZE_TAG,
        "system",
    )

    @classmethod
    def wrap_tag(cls, tag_name: str | None, raw_content: str | None) -> str:
        """使用指定 XML 风格边界标签包裹不可信文本并转义保留边界标签。"""
        if not tag_name or not tag_name.strip() or raw_content is None:
            return ""
        normalized_tag = tag_name.strip()
        cleaned = cls._strip_disallowed_control_chars(
            raw_content.replace("\r\n", "\n").replace("\r", "\n")
        ).strip()
        if not cleaned:
            return ""
        escaped = cls._escape_boundary_tags(cleaned, normalized_tag)
        return f"<{normalized_tag}>\n{escaped}\n</{normalized_tag}>"

    @staticmethod
    def sanitize_inline_field(raw: str | None, max_chars: int = 80) -> str:
        """将内联元数据字段清洗为单行文本并按字符上限截断。"""
        if raw is None:
            return ""
        out: list[str] = []
        prev_space = False
        for ch in raw:
            if ch in {"\r", "\n", "\t"} or ch.isspace():
                if not prev_space and out:
                    out.append(" ")
                    prev_space = True
            elif unicodedata.category(ch) != "Cc":
                out.append(ch)
                prev_space = False
        collapsed = "".join(out).strip()
        if max_chars > 0 and len(collapsed) > max_chars:
            return collapsed[:max_chars].strip()
        return collapsed

    @staticmethod
    def _strip_disallowed_control_chars(text: str) -> str:
        return "".join(
            ch for ch in text if ch in {"\n", "\t"} or unicodedata.category(ch) != "Cc"
        )

    @classmethod
    def _escape_boundary_tags(cls, text: str, target_tag: str) -> str:
        tags = list(dict.fromkeys((*cls._RESERVED_BOUNDARY_TAGS, target_tag)))
        alt = "|".join(re.escape(tag) for tag in tags if tag)
        pattern = re.compile(rf"<\s*/?\s*(?:{alt})\b[^>]*>", re.IGNORECASE)
        return pattern.sub(
            lambda m: m.group(0).replace("<", "&lt;").replace(">", "&gt;"),
            text,
        )
