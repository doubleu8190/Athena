"""Markdown Skill 解析器（对应 MarkdownSkillParser.java）。"""

from __future__ import annotations

import re
from dataclasses import dataclass

import yaml
from web.domain_exception import DomainException

MAX_SKILL_NAME_CHARS = 120
MAX_SKILL_DESCRIPTION_CHARS = 1000
MAX_STARTER_PROMPT_CHARS = 2000
MAX_GUIDE_CHARS = 100_000

_SLUG_PATTERN = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$")
_FRONTMATTER_PATTERN = re.compile(
    r"\A---[ \t]*\n(?P<metadata>.*?)\n---[ \t]*(?:\n|\Z)",
    re.DOTALL,
)


@dataclass(frozen=True, slots=True)
class SkillMarkdownDraft:
    """解析后的标准 Skill Markdown 结构化草稿。"""

    name: str
    description: str
    slug: str | None
    starter_prompt: str | None
    guide: str


def _contains_disallowed_control_char(text: str) -> bool:
    return any((ord(ch) < 32 and ch not in {"\n", "\r", "\t"}) or ord(ch) == 127 for ch in text)


def _validate_optional_text(meta: dict[str, object], field: str, max_len: int) -> str | None:
    if field not in meta or meta[field] is None:
        return None
    val = meta[field]
    if not isinstance(val, str):
        raise DomainException(422, f"skill_{field}_invalid")
    trimmed = val.strip()
    if len(trimmed) > max_len or _contains_disallowed_control_char(trimmed):
        raise DomainException(422, f"skill_{field}_invalid")
    return trimmed


class MarkdownSkillParser:
    """解析带标准 YAML frontmatter 的 SKILL.md 文档。"""

    @staticmethod
    def parse(raw_markdown: str) -> tuple[dict[str, object], str]:
        """解析 YAML frontmatter 与正文 guide，并校验已声明字段类型与长度。"""
        text = (raw_markdown or "").replace("\r\n", "\n").replace("\r", "\n")
        if text.startswith("\ufeff"):
            text = text[1:]
        text = text.strip()
        if not text:
            raise DomainException(422, "skill_markdown_empty")
        if _contains_disallowed_control_char(text):
            raise DomainException(422, "skill_text_invalid")

        match = _FRONTMATTER_PATTERN.match(text)
        if not match:
            if len(text) > MAX_GUIDE_CHARS:
                raise DomainException(422, "skill_guide_too_large")
            return {}, text

        front_raw = match.group("metadata")
        body = text[match.end() :].strip()
        try:
            loaded = yaml.safe_load(front_raw)
        except yaml.YAMLError as exc:
            raise DomainException(422, "skill_frontmatter_invalid") from exc

        if loaded is None:
            meta: dict[str, object] = {}
        elif isinstance(loaded, dict):
            meta = dict(loaded)
        else:
            raise DomainException(422, "skill_frontmatter_invalid")

        # 校验标准 frontmatter 字段格式与长度约束
        name = _validate_optional_text(meta, "name", MAX_SKILL_NAME_CHARS)
        if name is not None:
            meta["name"] = name
        desc = _validate_optional_text(meta, "description", MAX_SKILL_DESCRIPTION_CHARS)
        if desc is not None:
            meta["description"] = desc
        starter_prompt = _validate_optional_text(meta, "starter_prompt", MAX_STARTER_PROMPT_CHARS)
        if starter_prompt is not None:
            meta["starter_prompt"] = starter_prompt

        if "slug" in meta and meta["slug"] is not None:
            raw_slug = meta["slug"]
            if not isinstance(raw_slug, str) or not _SLUG_PATTERN.match(raw_slug.strip()):
                raise DomainException(422, "skill_slug_invalid")
            meta["slug"] = raw_slug.strip()

        if len(body) > MAX_GUIDE_CHARS:
            raise DomainException(422, "skill_guide_too_large")
        return meta, body

    @classmethod
    def parse_strict(cls, raw_markdown: str) -> SkillMarkdownDraft:
        """严格解析 SKILL.md，要求 name、description 与正文 guide 均非空且合法。"""
        meta, guide = cls.parse(raw_markdown)
        name = str(meta.get("name") or "").strip()
        if not name:
            raise DomainException(422, "skill_name_missing")
        description = str(meta.get("description") or "").strip()
        if not description:
            raise DomainException(422, "skill_description_missing")
        if not guide:
            raise DomainException(422, "skill_guide_empty")
        raw_slug = meta.get("slug")
        raw_starter = meta.get("starter_prompt")
        return SkillMarkdownDraft(
            name=name,
            description=description,
            slug=str(raw_slug) if raw_slug else None,
            starter_prompt=str(raw_starter) if raw_starter else None,
            guide=guide,
        )
