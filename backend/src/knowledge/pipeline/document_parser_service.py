"""多格式文档解析器（对应 DocumentParserService.java，支持 TXT/MD/PDF/DOCX/XLSX/PPTX）。"""

from __future__ import annotations

import io
import re
from dataclasses import dataclass
from pathlib import PurePath
from typing import TYPE_CHECKING, Any

import docx
import openpyxl
import pypdfium2 as pdfium
from docx.oxml.table import CT_Tbl
from docx.oxml.text.paragraph import CT_P
from docx.table import Table
from docx.text.paragraph import Paragraph
from pptx import Presentation
from web.domain_exception import DomainException

if TYPE_CHECKING:
    from knowledge.client.remote_ocr_client import RemoteOcrClient

MAX_EXTRACTED_CHARS = 10_000_000
MAX_PDF_PAGES = 500

_TOC_DOT_LEADER = re.compile(r"[ \t]*(?:[.·…][ \t]*){4,}")
_EXCESS_NEWLINES = re.compile(r"\n{3,}")
_DIGITS = re.compile(r"\d+")
_MD_HEADING = re.compile(r"^(#{1,6})\s+(.+?)(?:\s+#+)?\s*$")
_MD_FENCE_OPEN = re.compile(r"^\s*(?:(`{3,})[^`]*|(~{3,}).*)$")

_TEXT_EXTENSIONS = {".txt", ".csv", ".json", ".log"}
_IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff"}


@dataclass(frozen=True, slots=True)
class ParsedBlock:
    """结构化解析文本块，携带原文片段与来源定位信息。"""

    text: str
    locator: dict[str, Any]
    kind: str = "text"


def _clean_toc_dot_leaders(text: str) -> str:
    return _TOC_DOT_LEADER.sub(" ", text)


def _clean_extracted_text(text: str) -> str:
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    normalized = _clean_toc_dot_leaders(normalized)
    normalized = _EXCESS_NEWLINES.sub("\n\n", normalized)
    return normalized.strip()


def _normalize_header_footer_line(line: str) -> str | None:
    stripped = line.strip()
    if not stripped or len(stripped) > 80:
        return None
    # 将页码等数字统一归一化为 #，便于识别跨页重复的页眉页脚
    return _DIGITS.sub("#", stripped)


def _strip_repeated_headers_footers(page_texts: list[str]) -> list[str]:
    """清理 PDF 多页间高频重复出现的页眉与页脚行。"""
    if len(page_texts) < 3:
        return page_texts

    header_counts: dict[str, int] = {}
    footer_counts: dict[str, int] = {}
    page_lines: list[list[str]] = []
    first_last_idx: list[tuple[int, int]] = []
    first_last_norm: list[tuple[str | None, str | None]] = []
    non_empty_pages = 0

    for page in page_texts:
        lines = page.split("\n")
        page_lines.append(lines)
        first = -1
        last = -1
        for i, line in enumerate(lines):
            if line.strip():
                if first == -1:
                    first = i
                last = i
        if first == -1:
            first_last_idx.append((-1, -1))
            first_last_norm.append((None, None))
            continue

        non_empty_pages += 1
        f_norm = _normalize_header_footer_line(lines[first])
        if f_norm is not None:
            header_counts[f_norm] = header_counts.get(f_norm, 0) + 1
        l_norm = _normalize_header_footer_line(lines[last]) if last > first else None
        if l_norm is not None:
            footer_counts[l_norm] = footer_counts.get(l_norm, 0) + 1
        first_last_idx.append((first, last))
        first_last_norm.append((f_norm, l_norm))

    if non_empty_pages < 3:
        return page_texts

    repeated_headers = {k for k, v in header_counts.items() if v / non_empty_pages >= 0.6}
    repeated_footers = {k for k, v in footer_counts.items() if v / non_empty_pages >= 0.6}
    if not repeated_headers and not repeated_footers:
        return page_texts

    result: list[str] = []
    for i, lines in enumerate(page_lines):
        first, last = first_last_idx[i]
        if first == -1:
            result.append("")
            continue
        f_norm, l_norm = first_last_norm[i]
        kept: list[str] = []
        for li, line in enumerate(lines):
            if li == first and f_norm is not None and f_norm in repeated_headers:
                continue
            if li == last and last > first and l_norm is not None and l_norm in repeated_footers:
                continue
            kept.append(line)
        result.append("\n".join(kept).strip())
    return result


def _col_index_to_letter(col_idx: int) -> str:
    """将 1-based 列号转换为 Excel 列字母（如 1 -> A, 27 -> AA）。"""
    letters: list[str] = []
    n = col_idx
    while n > 0:
        n, rem = divmod(n - 1, 26)
        letters.append(chr(65 + rem))
    return "".join(reversed(letters)) if letters else "A"


def _is_valid_image_magic(ext: str, content: bytes) -> bool:
    if len(content) < 4:
        return False
    if ext == ".png":
        return len(content) >= 8 and content[:8] == b"\x89PNG\r\n\x1a\n"
    if ext in {".jpg", ".jpeg"}:
        return content[:3] == b"\xff\xd8\xff"
    if ext == ".gif":
        return content[:6] in {b"GIF87a", b"GIF89a"}
    if ext == ".webp":
        return len(content) >= 12 and content[:4] == b"RIFF" and content[8:12] == b"WEBP"
    if ext == ".bmp":
        return content[:2] == b"BM"
    if ext in {".tif", ".tiff"}:
        return content[:4] in {b"II*\x00", b"MM\x00*"}
    return False


class DocumentParserService:
    """按文件后缀提取结构化文本块或纯文本内容用于知识切片。"""

    def __init__(
        self,
        ocr_client: RemoteOcrClient | None = None,
        min_text_chars: int = 20,
    ) -> None:
        self._ocr_client = ocr_client
        self._min_text_chars = max(0, min_text_chars)

    def parse(self, filename: str, content: bytes) -> str:
        """兼容入口：返回拼接后的纯文本。"""
        blocks = self.parse_blocks(filename, content)
        return "\n".join(b.text for b in blocks if b.text.strip())

    def parse_blocks(self, filename: str, content: bytes) -> list[ParsedBlock]:
        """解析受支持格式的字节内容为有序 ParsedBlock 列表。"""
        if not content:
            raise DomainException(422, "knowledge_file_size_invalid")
        ext = PurePath(filename).suffix.lower()
        if ext in {".doc", ".xls", ".ppt"}:
            raise DomainException(415, "knowledge_legacy_office_unsupported")

        if ext in _TEXT_EXTENSIONS:
            blocks = self._parse_plain_text(self._decode_utf8(content), ext)
        elif ext == ".md":
            blocks = self._parse_markdown(self._decode_utf8(content))
        elif ext == ".pdf":
            blocks = self._parse_pdf(filename, content)
        elif ext == ".docx":
            blocks = self._parse_docx(content)
        elif ext == ".xlsx":
            blocks = self._parse_xlsx(content)
        elif ext == ".pptx":
            blocks = self._parse_pptx(content)
        elif ext in _IMAGE_EXTENSIONS:
            blocks = self._parse_image(filename, ext, content)
        else:
            # 未知文本后缀兜底按 UTF-8 纯文本解析，保持历史兼容
            blocks = self._parse_plain_text(content.decode("utf-8", errors="replace"), ".txt")

        total_chars = 0
        for block in blocks:
            total_chars += len(block.text)
            if total_chars > MAX_EXTRACTED_CHARS:
                raise DomainException(413, "knowledge_extracted_text_limit")
        return blocks

    @staticmethod
    def _decode_utf8(content: bytes) -> str:
        return content.decode("utf-8", errors="replace")

    @staticmethod
    def _parse_plain_text(text: str, ext: str) -> list[ParsedBlock]:
        kind = "text" if ext == ".txt" else ext.lstrip(".")
        blocks: list[ParsedBlock] = []
        for idx, line in enumerate(text.splitlines(), start=1):
            cleaned = _clean_toc_dot_leaders(line).rstrip()
            if cleaned.strip():
                blocks.append(
                    ParsedBlock(
                        text=cleaned,
                        locator={"kind": kind, "start_line": idx, "end_line": idx},
                    )
                )
        return blocks

    @staticmethod
    def _parse_markdown(text: str) -> list[ParsedBlock]:
        lines = text.splitlines()
        blocks: list[ParsedBlock] = []
        heading_stack: list[tuple[int, str]] = []
        current_heading: str | None = None

        in_fence = False
        fence_char = ""
        fence_len = 0
        fence_start_line = 0
        fence_lines: list[str] = []

        for idx, line in enumerate(lines, start=1):
            if in_fence:
                fence_lines.append(line)
                stripped = line.strip()
                if len(stripped) >= fence_len and set(stripped) == {fence_char}:
                    blocks.append(
                        ParsedBlock(
                            text="\n".join(fence_lines),
                            locator={
                                "kind": "markdown",
                                "start_line": fence_start_line,
                                "end_line": idx,
                                "heading": current_heading,
                            },
                            kind="code",
                        )
                    )
                    in_fence = False
                    fence_lines.clear()
                continue

            fence_match = _MD_FENCE_OPEN.match(line)
            if fence_match:
                marker = fence_match.group(1) or fence_match.group(2)
                in_fence = True
                fence_char = marker[0]
                fence_len = len(marker)
                fence_start_line = idx
                fence_lines = [line]
                continue

            heading_match = _MD_HEADING.match(line)
            if heading_match:
                level = len(heading_match.group(1))
                title = heading_match.group(2).strip()
                while heading_stack and heading_stack[-1][0] >= level:
                    heading_stack.pop()
                heading_stack.append((level, title))
                current_heading = " > ".join(item[1] for item in heading_stack)
                blocks.append(
                    ParsedBlock(
                        text=line.rstrip(),
                        locator={
                            "kind": "markdown",
                            "start_line": idx,
                            "end_line": idx,
                            "heading": current_heading,
                        },
                    )
                )
                continue

            cleaned = _clean_toc_dot_leaders(line).rstrip()
            if cleaned.strip():
                blocks.append(
                    ParsedBlock(
                        text=cleaned,
                        locator={
                            "kind": "markdown",
                            "start_line": idx,
                            "end_line": idx,
                            "heading": current_heading,
                        },
                    )
                )

        if in_fence and fence_lines:
            blocks.append(
                ParsedBlock(
                    text="\n".join(fence_lines),
                    locator={
                        "kind": "markdown",
                        "start_line": fence_start_line,
                        "end_line": len(lines),
                        "heading": current_heading,
                    },
                    kind="code",
                )
            )
        return blocks

    def _parse_image(self, filename: str, ext: str, content: bytes) -> list[ParsedBlock]:
        if not _is_valid_image_magic(ext, content):
            raise DomainException(422, "knowledge_image_invalid")
        if self._ocr_client is None or not self._ocr_client.is_configured:
            raise DomainException(422, "knowledge_ocr_unavailable")
        recognized = _clean_extracted_text(self._ocr_client.recognize_image(filename, content))
        if not recognized:
            return []
        return [
            ParsedBlock(
                text=recognized,
                locator={"kind": "image", "page": 1},
            )
        ]

    def _parse_pdf(self, filename: str, content: bytes) -> list[ParsedBlock]:
        if len(content) < 5 or content[:5] != b"%PDF-":
            raise DomainException(422, "knowledge_file_signature_invalid")

        pdf: pdfium.PdfDocument | None = None
        try:
            pdf = pdfium.PdfDocument(content)
            page_count = len(pdf)
            if page_count > MAX_PDF_PAGES:
                raise DomainException(422, "knowledge_pdf_page_limit")

            raw_pages: list[str] = []
            for page_idx in range(page_count):
                page = pdf[page_idx]
                textpage = page.get_textpage()
                try:
                    raw_text = textpage.get_text_range()
                finally:
                    textpage.close()
                    page.close()
                raw_pages.append(_clean_extracted_text(raw_text))
        except DomainException:
            raise
        except Exception as exc:
            raise DomainException(422, "knowledge_pdf_invalid") from exc
        finally:
            if pdf is not None:
                pdf.close()

        # 混合型 PDF 按页检测文本稀疏页，交由独立 OCR 服务分批补齐后回填对应页码
        if self._ocr_client is not None and self._ocr_client.is_configured:
            sparse_pages = [
                idx + 1
                for idx, page_text in enumerate(raw_pages)
                if len(page_text) < self._min_text_chars
            ]
            if sparse_pages:
                ocr_texts = self._ocr_client.recognize_pdf_pages(filename, content, sparse_pages)
                for page_no, ocr_text in ocr_texts.items():
                    cleaned_ocr = _clean_extracted_text(ocr_text)
                    if cleaned_ocr and 1 <= page_no <= len(raw_pages):
                        raw_pages[page_no - 1] = cleaned_ocr

        cleaned_pages = _strip_repeated_headers_footers(raw_pages)
        blocks: list[ParsedBlock] = []
        for page_idx, text in enumerate(cleaned_pages, start=1):
            if text:
                blocks.append(
                    ParsedBlock(
                        text=text,
                        locator={"kind": "pdf", "page": page_idx},
                    )
                )
        return blocks

    @staticmethod
    def _parse_docx(content: bytes) -> list[ParsedBlock]:
        try:
            doc = docx.Document(io.BytesIO(content))
        except Exception as exc:
            raise DomainException(422, "knowledge_office_archive_invalid") from exc

        blocks: list[ParsedBlock] = []
        current_heading: str | None = None
        table_idx = 0

        # 按文档正文 XML 顺序遍历段落与表格，保留标题与表格上下文关系
        for child in doc.element.body.iterchildren():
            if isinstance(child, CT_P):
                para = Paragraph(child, doc)
                text = _clean_toc_dot_leaders(para.text or "").strip()
                if not text:
                    continue
                style_name = para.style.name if para.style is not None and para.style.name else ""
                if style_name.lower().startswith("heading"):
                    current_heading = text
                blocks.append(
                    ParsedBlock(
                        text=text,
                        locator={"kind": "docx", "heading": current_heading},
                    )
                )
            elif isinstance(child, CT_Tbl):
                table_idx += 1
                shape = f"Table {table_idx}"
                table = Table(child, doc)
                for row in table.rows:
                    cells = [cell.text.strip() if cell.text else "" for cell in row.cells]
                    row_text = " | ".join(c for c in cells if c).strip()
                    if row_text:
                        blocks.append(
                            ParsedBlock(
                                text=row_text,
                                locator={
                                    "kind": "docx",
                                    "heading": current_heading,
                                    "shape": shape,
                                },
                                kind="table_row",
                            )
                        )
        return blocks

    @staticmethod
    def _parse_xlsx(content: bytes) -> list[ParsedBlock]:
        try:
            wb = openpyxl.load_workbook(io.BytesIO(content), read_only=True, data_only=True)
        except Exception as exc:
            raise DomainException(422, "knowledge_office_archive_invalid") from exc

        blocks: list[ParsedBlock] = []
        try:
            for sheet in wb.worksheets:
                sheet_name = sheet.title
                for row_idx, row in enumerate(sheet.iter_rows(values_only=True), start=1):
                    non_empty_cols: list[tuple[int, str]] = []
                    for col_idx, cell in enumerate(row, start=1):
                        if cell is not None:
                            val = str(cell).strip()
                            if val:
                                non_empty_cols.append((col_idx, val))
                    if not non_empty_cols:
                        continue
                    first_col = _col_index_to_letter(non_empty_cols[0][0])
                    last_col = _col_index_to_letter(non_empty_cols[-1][0])
                    cell_range = f"{first_col}{row_idx}:{last_col}{row_idx}"
                    row_text = " | ".join(val for _, val in non_empty_cols)
                    blocks.append(
                        ParsedBlock(
                            text=row_text,
                            locator={
                                "kind": "xlsx",
                                "sheet": sheet_name,
                                "start_line": row_idx,
                                "end_line": row_idx,
                                "cell_range": cell_range,
                            },
                            kind="table_row",
                        )
                    )
        finally:
            wb.close()
        return blocks

    @staticmethod
    def _parse_pptx(content: bytes) -> list[ParsedBlock]:
        try:
            prs = Presentation(io.BytesIO(content))
        except Exception as exc:
            raise DomainException(422, "knowledge_office_archive_invalid") from exc

        blocks: list[ParsedBlock] = []
        for slide_idx, slide in enumerate(prs.slides, start=1):
            for shape in slide.shapes:
                shape_name = getattr(shape, "name", None) or None
                if getattr(shape, "has_table", False):
                    for row in shape.table.rows:
                        cells = [
                            cell.text.strip()
                            for cell in row.cells
                            if cell.text and cell.text.strip()
                        ]
                        row_text = " | ".join(cells).strip()
                        if row_text:
                            blocks.append(
                                ParsedBlock(
                                    text=row_text,
                                    locator={
                                        "kind": "pptx",
                                        "slide": slide_idx,
                                        "shape": shape_name,
                                    },
                                    kind="table_row",
                                )
                            )
                elif hasattr(shape, "text") and shape.text and shape.text.strip():
                    cleaned = _clean_toc_dot_leaders(shape.text).strip()
                    if cleaned:
                        blocks.append(
                            ParsedBlock(
                                text=cleaned,
                                locator={
                                    "kind": "pptx",
                                    "slide": slide_idx,
                                    "shape": shape_name,
                                },
                            )
                        )
        return blocks
