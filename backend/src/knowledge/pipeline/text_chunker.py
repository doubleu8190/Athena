"""文本分块与索引上下文头拼装器（对应 TextChunker.java）。"""

from __future__ import annotations

import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from knowledge.pipeline.document_parser_service import ParsedBlock

_SENTENCE_END_PUNCT = frozenset("。！？；.!?;")
_CLAUSE_SPACE_SEPS = frozenset("，, \t")
_IGNORED_CONTEXT_HEADINGS = frozenset({"normal", "body text", "default paragraph font", "正文"})
_TABLE_PLACEHOLDER_HEADING = re.compile(r"^table \d+$", re.IGNORECASE)


@dataclass(frozen=True, slots=True)
class ChunkPiece:
    """单个输出分片（正文、来源定位信息与估算长度）。"""

    content: str
    locator: dict[str, Any]
    char_count: int


def _is_ascii_alnum(ch: str) -> bool:
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9")


def _find_natural_split_end(text: str, pos: int, max_end: int) -> int:
    """在 [pos, max_end] 尾部 20% 窗口内优先按段落、换行、句末标点和子句分隔符切分。"""
    window = max(1, (max_end - pos) // 5)
    min_end = max(pos + 1, max_end - window)

    para_idx = text.rfind("\n\n", min_end, max_end)
    if para_idx >= min_end:
        return para_idx + 2

    line_idx = text.rfind("\n", min_end, max_end)
    if line_idx >= min_end:
        return line_idx + 1

    text_len = len(text)
    for idx in range(max_end - 1, min_end - 1, -1):
        ch = text[idx]
        if ch not in _SENTENCE_END_PUNCT:
            continue
        # 避免将小数点（如 3.14）误判为英文句号
        if (
            ch == "."
            and idx > 0
            and idx + 1 < text_len
            and text[idx - 1].isdigit()
            and text[idx + 1].isdigit()
        ):
            continue
        return idx + 1

    for idx in range(max_end - 1, min_end - 1, -1):
        if text[idx] in _CLAUSE_SPACE_SEPS:
            return idx + 1

    # 若自然边界均不可用，尽量避免在 ASCII 单词/数字中间截断
    if (
        pos < max_end < text_len
        and _is_ascii_alnum(text[max_end - 1])
        and _is_ascii_alnum(text[max_end])
    ):
        cursor = max_end - 1
        while cursor > min_end and _is_ascii_alnum(text[cursor - 1]):
            cursor -= 1
        if cursor > min_end:
            return cursor
    return max_end


def _split_long_text(
    text: str,
    *,
    chunk_chars: int,
    overlap_chars: int,
    prefix: str = "",
) -> list[str]:
    """带自然边界与重叠窗口的长文本切分。"""
    cleaned = text.strip()
    if not cleaned:
        return []
    effective_limit = max(1, chunk_chars - len(prefix))
    effective_overlap = min(max(0, overlap_chars), effective_limit // 2)

    pieces: list[str] = []
    pos = 0
    total = len(cleaned)
    while pos < total:
        while pos < total and cleaned[pos].isspace():
            pos += 1
        if pos >= total:
            break
        max_end = min(total, pos + effective_limit)
        if max_end >= total:
            tail = cleaned[pos:total].rstrip()
            if tail:
                pieces.append(f"{prefix}{tail}")
            break

        split_end = _find_natural_split_end(cleaned, pos, max_end)
        piece = cleaned[pos:split_end].rstrip()
        if not piece:
            pos = split_end
            continue
        pieces.append(f"{prefix}{piece}")

        next_pos = max(pos + 1, split_end - effective_overlap)
        # 避免重叠起点落在 ASCII 单词中间
        if (
            pos < next_pos < split_end
            and _is_ascii_alnum(cleaned[next_pos - 1])
            and _is_ascii_alnum(cleaned[next_pos])
        ):
            adjusted = next_pos
            while adjusted < split_end and not cleaned[adjusted].isspace():
                adjusted += 1
            while adjusted < split_end and cleaned[adjusted].isspace():
                adjusted += 1
            if adjusted < split_end:
                next_pos = adjusted
        while next_pos < split_end and cleaned[next_pos].isspace():
            next_pos += 1
        if next_pos <= pos:
            next_pos = split_end
        pos = next_pos
    return pieces


def _merge_locators(first: dict[str, Any], last: dict[str, Any]) -> dict[str, Any]:
    """合并同一分片内首个与末个文本块的定位信息。"""
    merged = dict(first)
    end_line = last.get("end_line") or last.get("start_line")
    if end_line is not None:
        merged["end_line"] = end_line

    first_range = first.get("cell_range")
    last_range = last.get("cell_range")
    if isinstance(first_range, str) and isinstance(last_range, str):
        first_start = first_range.split(":", 1)[0]
        last_end = last_range.rsplit(":", 1)[-1]
        merged["cell_range"] = f"{first_start}:{last_end}"
    elif last_range is not None:
        merged["cell_range"] = last_range

    first_shape = first.get("shape")
    last_shape = last.get("shape")
    if first_shape != last_shape:
        if first_shape and last_shape:
            merged["shape"] = f"{first_shape}-{last_shape}"
        else:
            merged["shape"] = first_shape or last_shape
    return merged


class TextChunker:
    """按自然边界切分文档并拼装带文档/章节定位头的检索索引文本。"""

    DEFAULT_CHUNK_CHARS = 1200
    DEFAULT_OVERLAP_CHARS = 150

    @classmethod
    def split(
        cls,
        text: str,
        *,
        chunk_chars: int = DEFAULT_CHUNK_CHARS,
        overlap_chars: int = DEFAULT_OVERLAP_CHARS,
    ) -> list[str]:
        """兼容入口：按自然边界切分纯文本。"""
        if not text or not text.strip():
            return []
        return _split_long_text(text, chunk_chars=chunk_chars, overlap_chars=overlap_chars)

    @classmethod
    def split_blocks(
        cls,
        blocks: Sequence[ParsedBlock],
        *,
        chunk_chars: int = DEFAULT_CHUNK_CHARS,
        overlap_chars: int = DEFAULT_OVERLAP_CHARS,
    ) -> list[ChunkPiece]:
        """将结构化 ParsedBlock 列表切分为保留定位与代码块/表格隔离语义的分片集合。"""
        if not blocks:
            return []

        output: list[ChunkPiece] = []
        buf_lines: list[str] = []
        buf_len = 0
        buf_first_loc: dict[str, Any] | None = None
        buf_last_loc: dict[str, Any] | None = None
        buf_region: tuple[Any, ...] | None = None
        buf_table_key: tuple[Any, ...] | None = None

        cur_table_key: tuple[Any, ...] | None = None
        cur_table_header: str | None = None

        def flush_buffer() -> None:
            nonlocal buf_len, buf_first_loc, buf_last_loc, buf_region, buf_table_key
            if not buf_lines or buf_first_loc is None or buf_last_loc is None:
                return
            joined = "\n".join(buf_lines)
            merged_loc = (
                buf_first_loc
                if len(buf_lines) == 1
                else _merge_locators(buf_first_loc, buf_last_loc)
            )
            output.append(ChunkPiece(content=joined, locator=merged_loc, char_count=len(joined)))
            buf_lines.clear()
            buf_len = 0
            buf_first_loc = None
            buf_last_loc = None
            buf_region = None
            buf_table_key = None

        for block in blocks:
            text = (block.text or "").strip()
            if not text:
                continue
            loc = dict(block.locator) if block.locator else {"kind": "text"}
            is_code = block.kind == "code"
            is_table_row = block.kind == "table_row" or loc.get("kind") == "xlsx"

            # 1. 代码块严格隔离，不与前后正文合并
            if is_code:
                flush_buffer()
                cur_table_key = None
                cur_table_header = None
                if len(text) <= chunk_chars:
                    output.append(ChunkPiece(content=text, locator=loc, char_count=len(text)))
                else:
                    for part in _split_long_text(
                        text, chunk_chars=chunk_chars, overlap_chars=overlap_chars
                    ):
                        output.append(ChunkPiece(content=part, locator=loc, char_count=len(part)))
                continue

            # 2. 表格行合并与跨分片表头重复
            if is_table_row:
                t_key = (loc.get("kind"), loc.get("sheet"), loc.get("shape"))
                if cur_table_key != t_key:
                    cur_table_key = t_key
                    cur_table_header = text

                if buf_lines and buf_table_key == t_key:
                    candidate_len = buf_len + 1 + len(text)
                    if candidate_len <= chunk_chars:
                        buf_lines.append(text)
                        buf_len = candidate_len
                        buf_last_loc = loc
                        continue
                    flush_buffer()
                    if (
                        cur_table_header is not None
                        and cur_table_header != text
                        and len(cur_table_header) <= chunk_chars // 2
                    ):
                        with_header = f"{cur_table_header}\n{text}"
                        if len(with_header) <= chunk_chars:
                            buf_lines.append(with_header)
                            buf_len = len(with_header)
                            buf_first_loc = loc
                            buf_last_loc = loc
                            buf_table_key = t_key
                        else:
                            for part in _split_long_text(
                                text,
                                chunk_chars=chunk_chars,
                                overlap_chars=overlap_chars,
                                prefix=f"{cur_table_header}\n",
                            ):
                                output.append(
                                    ChunkPiece(content=part, locator=loc, char_count=len(part))
                                )
                        continue

                flush_buffer()
                if len(text) <= chunk_chars:
                    buf_lines.append(text)
                    buf_len = len(text)
                    buf_first_loc = loc
                    buf_last_loc = loc
                    buf_table_key = t_key
                else:
                    for part in _split_long_text(
                        text, chunk_chars=chunk_chars, overlap_chars=overlap_chars
                    ):
                        output.append(ChunkPiece(content=part, locator=loc, char_count=len(part)))
                continue

            # 3. 普通文本块：按同区域（文档类型/页码/标题/幻灯片/工作表）合并短块
            cur_table_key = None
            cur_table_header = None
            region = (
                loc.get("kind"),
                loc.get("page"),
                loc.get("heading"),
                loc.get("slide"),
                loc.get("sheet"),
            )
            if buf_lines and buf_region == region:
                candidate_len = buf_len + 1 + len(text)
                if candidate_len <= chunk_chars:
                    buf_lines.append(text)
                    buf_len = candidate_len
                    buf_last_loc = loc
                    continue

            flush_buffer()
            if len(text) <= chunk_chars:
                buf_lines.append(text)
                buf_len = len(text)
                buf_first_loc = loc
                buf_last_loc = loc
                buf_region = region
            else:
                for part in _split_long_text(
                    text, chunk_chars=chunk_chars, overlap_chars=overlap_chars
                ):
                    output.append(ChunkPiece(content=part, locator=loc, char_count=len(part)))

        flush_buffer()
        return output

    @staticmethod
    def build_index_text(
        content: str,
        locator: Mapping[str, Any] | None,
        title: str | None,
    ) -> str:
        """为向量化与精排构造带文档标题及章节/工作表/幻灯片定位头的索引文本。"""
        parts: list[str] = []
        if title and title.strip():
            parts.append(f"文档: {title.strip()}")
        if locator:
            heading = locator.get("heading")
            if isinstance(heading, str) and heading.strip():
                h_clean = heading.strip()
                if (
                    h_clean.lower() not in _IGNORED_CONTEXT_HEADINGS
                    and not _TABLE_PLACEHOLDER_HEADING.match(h_clean)
                ):
                    parts.append(f"章节: {h_clean}")
            sheet = locator.get("sheet")
            if isinstance(sheet, str) and sheet.strip():
                parts.append(f"工作表: {sheet.strip()}")
            slide = locator.get("slide")
            if slide is not None:
                parts.append(f"幻灯片: {slide}")
        if not parts:
            return content
        return f"[{' | '.join(parts)}]\n{content}"
