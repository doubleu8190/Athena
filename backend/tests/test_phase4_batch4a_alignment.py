"""Phase 4 Batch 4A（knowledge / skill / mcp）业务逻辑对齐单元测试。"""

from __future__ import annotations

import io
import json
import stat
import sys
import zipfile
from datetime import UTC, datetime
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

import docx
import httpx
import openpyxl
import pytest
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.pipeline.document_parser_service import DocumentParserService, ParsedBlock
from knowledge.pipeline.text_chunker import TextChunker
from knowledge.worker.knowledge_worker_scheduler import KnowledgeWorkerScheduler
from mcp.client.mcp_transport_client import McpTransportClient
from pptx import Presentation
from sandbox.sandbox_models import SandboxExecutionResult
from skill.model.skill_models import (
    AdminSkillMarkdownVersionRequest,
    CreateMarkdownSkillRequest,
    SkillConfigurationRequest,
)
from skill.runtime.markdown_skill_parser import MarkdownSkillParser
from skill.runtime.skill_package_service import SkillPackageService
from skill.runtime.skill_script_executor import SkillScriptExecutor
from skill.service.skill_service import SkillService
from web.domain_exception import DomainException


def _build_minimal_pdf(pages: list[list[str]]) -> bytes:
    """构造多页有效 PDF 字节流（含真实可提取文本对象），用于测试 pypdfium2 提取与页眉页脚清理。"""
    objects: list[bytes] = []
    # 1: Catalog, 2: Pages, 3: Font
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    kids_refs = " ".join(f"{4 + i * 2} 0 R" for i in range(len(pages)))
    objects.append(f"<< /Type /Pages /Kids [{kids_refs}] /Count {len(pages)} >>".encode("ascii"))
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

    for i, lines in enumerate(pages):
        page_obj_id = 4 + i * 2
        content_obj_id = page_obj_id + 1
        stream_ops = ["BT", "/F1 12 Tf"]
        y = 760
        for line in lines:
            escaped = line.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
            stream_ops.append(f"1 0 0 1 50 {y} Tm ({escaped}) Tj")
            y -= 24
        stream_ops.append("ET")
        stream_bytes = "\n".join(stream_ops).encode("latin-1")
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 3 0 R >> >> /Contents {content_obj_id} 0 R >>".encode(
                "ascii"
            )
        )
        objects.append(
            f"<< /Length {len(stream_bytes)} >>\nstream\n".encode("ascii")
            + stream_bytes
            + b"\nendstream"
        )

    buf = io.BytesIO()
    buf.write(b"%PDF-1.4\n")
    offsets: list[int] = [0]
    for idx, obj in enumerate(objects, start=1):
        offsets.append(buf.tell())
        buf.write(f"{idx} 0 obj\n".encode("ascii"))
        buf.write(obj)
        buf.write(b"\nendobj\n")
    xref_pos = buf.tell()
    buf.write(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode("ascii"))
    for off in offsets[1:]:
        buf.write(f"{off:010d} 00000 n \n".encode("ascii"))
    trailer = f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n"
    buf.write(trailer.encode("ascii"))
    return buf.getvalue()


# ==================== 1. Knowledge 测试 ====================


def test_document_parser_pdf_and_structured_formats() -> None:
    parser = DocumentParserService()

    # 1. PDF 真实提取与重复页眉/页脚清理
    pdf_bytes = _build_minimal_pdf(
        [
            ["Athena Confidential Header", "Body page one content", "Page 1"],
            ["Athena Confidential Header", "Body page two content", "Page 2"],
            ["Athena Confidential Header", "Body page three content", "Page 3"],
        ]
    )
    pdf_blocks = parser.parse_blocks("manual.pdf", pdf_bytes)
    assert len(pdf_blocks) == 3
    assert pdf_blocks[0].locator == {"kind": "pdf", "page": 1}
    assert "Body page one content" in pdf_blocks[0].text
    assert "Athena Confidential Header" not in pdf_blocks[0].text
    assert "Page 1" not in pdf_blocks[0].text

    # 2. Markdown 标题层级与代码块隔离
    md_bytes = b"# Top\n\n## Sub\nHello world\n```python\nprint(1)\n```\n"
    md_blocks = parser.parse_blocks("guide.md", md_bytes)
    assert any(
        b.locator.get("heading") == "Top > Sub" and b.text == "Hello world" for b in md_blocks
    )
    code_blocks = [b for b in md_blocks if b.kind == "code"]
    assert len(code_blocks) == 1
    assert code_blocks[0].locator.get("heading") == "Top > Sub"

    # 3. DOCX 段落与表格
    doc = docx.Document()
    doc.add_heading("Section A", level=1)
    doc.add_paragraph("Paragraph inside section A")
    tbl = doc.add_table(rows=2, cols=2)
    tbl.cell(0, 0).text = "Col1"
    tbl.cell(0, 1).text = "Col2"
    tbl.cell(1, 0).text = "Val1"
    tbl.cell(1, 1).text = "Val2"
    docx_buf = io.BytesIO()
    doc.save(docx_buf)
    docx_blocks = parser.parse_blocks("spec.docx", docx_buf.getvalue())
    assert any(
        b.locator.get("heading") == "Section A" and "Paragraph" in b.text for b in docx_blocks
    )
    assert any(b.kind == "table_row" and b.text == "Val1 | Val2" for b in docx_blocks)

    # 4. XLSX 工作表与单元格范围
    wb = openpyxl.Workbook()
    ws = wb.active
    assert ws is not None
    ws.title = "Metrics"
    ws.append(["Name", "Score"])
    ws.append(["Athena", 99])
    xlsx_buf = io.BytesIO()
    wb.save(xlsx_buf)
    xlsx_blocks = parser.parse_blocks("data.xlsx", xlsx_buf.getvalue())
    assert xlsx_blocks[0].locator["sheet"] == "Metrics"
    assert xlsx_blocks[0].locator["cell_range"] == "A1:B1"
    assert xlsx_blocks[1].text == "Athena | 99"

    # 5. PPTX 幻灯片编号
    prs = Presentation()
    slide = prs.slides.add_slide(prs.slide_layouts[1])
    if slide.shapes.title:
        slide.shapes.title.text = "Slide Title 1"
    pptx_buf = io.BytesIO()
    prs.save(pptx_buf)
    pptx_blocks = parser.parse_blocks("deck.pptx", pptx_buf.getvalue())
    assert len(pptx_blocks) >= 1
    assert pptx_blocks[0].locator["slide"] == 1
    assert "Slide Title 1" in pptx_blocks[0].text
    assert "Slide Title 1" in parser.parse("deck.pptx", pptx_buf.getvalue())


def test_text_chunker_natural_boundaries_and_blocks() -> None:
    # 小数点 3.14 不应被当作句末断句
    text = "第一句内容是关于 3.14 的圆周率说明。第二句继续解释计算精度！第三句结尾。"
    chunks = TextChunker.split(text, chunk_chars=30, overlap_chars=5)
    assert len(chunks) >= 2
    assert not any(c.endswith("3.") for c in chunks)

    blocks = [
        ParsedBlock(
            text="Col1 | Col2",
            locator={"kind": "xlsx", "sheet": "S1", "start_line": 1, "end_line": 1},
            kind="table_row",
        ),
        ParsedBlock(
            text="Row1 | A" * 15,
            locator={"kind": "xlsx", "sheet": "S1", "start_line": 2, "end_line": 2},
            kind="table_row",
        ),
        ParsedBlock(
            text="Row2 | B" * 15,
            locator={"kind": "xlsx", "sheet": "S1", "start_line": 3, "end_line": 3},
            kind="table_row",
        ),
        ParsedBlock(
            text="print('isolated')", locator={"kind": "markdown", "heading": "H1"}, kind="code"
        ),
    ]
    pieces = TextChunker.split_blocks(blocks, chunk_chars=160, overlap_chars=20)
    # 表头应在第二个表格分片重复出现，且代码块严格隔离
    assert pieces[0].content.startswith("Col1 | Col2")
    assert pieces[1].content.startswith("Col1 | Col2")
    assert pieces[-1].content == "print('isolated')"
    idx_text = TextChunker.build_index_text("正文", {"heading": "第一章", "slide": 2}, "手册")
    assert "[文档: 手册 | 章节: 第一章 | 幻灯片: 2]" in idx_text


def test_chinese_tokenizer_mixed_and_tsquery() -> None:
    tok = ChineseTokenizer()
    tokens = tok.tokenize("升级到 Athena_v2.1.0 知识库引擎")
    assert "athena_v2.1.0" in tokens
    assert "知识" in tokens or "知识库" in tokens
    tsq = tok.build_ts_query(["的", "athena_v2.1.0", "知识库"])
    assert "'athena_v2.1.0'" in tsq
    assert "'的'" not in tsq


@pytest.mark.anyio
async def test_knowledge_worker_scheduler_success_failure_and_owner_limit() -> None:
    now = datetime.now(UTC)
    job = SimpleNamespace(
        id="kj_1",
        owner_id="u_1",
        kind="ingestion",
        document_id="kdoc_1",
        version_id="kver_1",
        status="processing",
        error_code=None,
        updated_at=now,
    )
    doc = SimpleNamespace(
        id="kdoc_1",
        knowledge_base_id="kb_1",
        title="测试文档",
        active_version_id=None,
        pending_version_id="kver_1",
        updated_at=now,
    )
    ver = SimpleNamespace(
        id="kver_1",
        document_id="kdoc_1",
        source_id="ksrc_1",
        state="processing",
        profile_id="remote:text-embedding-3-small:1536",
        error_code=None,
        chunk_count=0,
        completed_at=None,
    )
    src = SimpleNamespace(id="ksrc_1", text_content=None, storage_key="k/1.md", filename="1.md")

    job_repository = SimpleNamespace(
        claim_next=AsyncMock(return_value=job), update_entity=AsyncMock()
    )
    doc_repository = SimpleNamespace(
        select_by_id=AsyncMock(return_value=doc), update_entity=AsyncMock()
    )
    ver_repository = SimpleNamespace(
        select_by_id=AsyncMock(return_value=ver), update_entity=AsyncMock()
    )
    src_repository = SimpleNamespace(select_by_id=AsyncMock(return_value=src))
    chunk_repository = SimpleNamespace(insert_batch=AsyncMock())
    embedding_client = SimpleNamespace(
        is_configured=True,
        profile_id="remote:text-embedding-3-small:1536",
        embed=AsyncMock(side_effect=lambda batch: [[0.1, 0.2] for _ in batch]),
    )
    token_counter = SimpleNamespace(count_tokens=lambda s: max(1, len(s) // 4))
    storage = SimpleNamespace(get_bytes=AsyncMock(return_value=b"# Title\n\nContent line"))

    scheduler = KnowledgeWorkerScheduler(
        job_repository=job_repository,  # type: ignore[arg-type]
        document_repository=doc_repository,  # type: ignore[arg-type]
        version_repository=ver_repository,  # type: ignore[arg-type]
        source_repository=src_repository,  # type: ignore[arg-type]
        chunk_repository=chunk_repository,  # type: ignore[arg-type]
        parser=DocumentParserService(),
        tokenizer=ChineseTokenizer(),
        embedding_client=embedding_client,  # type: ignore[arg-type]
        token_counter=token_counter,  # type: ignore[arg-type]
        storage=storage,  # type: ignore[arg-type]
        embed_batch_size=1,
    )
    assert await scheduler.process_one() is True
    assert job.status == "completed"
    assert ver.state == "ready"
    assert doc.active_version_id == "kver_1"
    assert doc.pending_version_id is None
    assert chunk_repository.insert_batch.await_count == 1

    # 失败场景：解析损坏 PDF 时，应标记 job/version 为 failed 并清理 pending_version_id
    bad_job = SimpleNamespace(
        id="kj_2",
        owner_id="u_1",
        kind="ingestion",
        document_id="kdoc_2",
        version_id="kver_2",
        status="processing",
        error_code=None,
        updated_at=now,
    )
    bad_doc = SimpleNamespace(
        id="kdoc_2",
        knowledge_base_id="kb_1",
        title="损坏PDF",
        active_version_id=None,
        pending_version_id="kver_2",
        updated_at=now,
    )
    bad_ver = SimpleNamespace(
        id="kver_2",
        document_id="kdoc_2",
        source_id="ksrc_2",
        state="processing",
        profile_id="remote:text-embedding-3-small:1536",
        error_code=None,
        chunk_count=0,
        completed_at=None,
    )
    bad_src = SimpleNamespace(
        id="ksrc_2", text_content=None, storage_key="k/bad.pdf", filename="bad.pdf"
    )
    job_repository.claim_next = AsyncMock(return_value=bad_job)
    doc_repository.select_by_id = AsyncMock(return_value=bad_doc)
    ver_repository.select_by_id = AsyncMock(return_value=bad_ver)
    src_repository.select_by_id = AsyncMock(return_value=bad_src)
    storage.get_bytes = AsyncMock(return_value=b"NOT_A_PDF")

    assert await scheduler.process_one() is True
    assert bad_job.status == "failed"
    assert bad_job.error_code == "knowledge_file_signature_invalid"
    assert bad_ver.state == "failed"
    assert bad_ver.error_code == "knowledge_file_signature_invalid"
    assert bad_doc.pending_version_id is None


# ==================== 2. Skill 测试 ====================


def test_skill_package_symlink_and_utf8_validation() -> None:
    # 1. 拦截符号链接
    symlink_buf = io.BytesIO()
    with zipfile.ZipFile(symlink_buf, "w") as zf:
        zf.writestr("SKILL.md", "---\nname: demo\ndescription: desc\n---\n# Guide\n")
        info = zipfile.ZipInfo("scripts/link.py")
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        zf.writestr(info, b"/etc/passwd")
    with pytest.raises(DomainException) as exc_info:
        SkillPackageService.inspect_package(symlink_buf.getvalue())
    assert exc_info.value.code == "skill_package_symlink_forbidden"

    # 2. 拦截非 UTF-8 SKILL.md
    bad_utf8_buf = io.BytesIO()
    with zipfile.ZipFile(bad_utf8_buf, "w") as zf:
        zf.writestr("SKILL.md", b"\xff\xfe\x00\x00")
    with pytest.raises(DomainException) as exc_utf8:
        SkillPackageService.inspect_package(bad_utf8_buf.getvalue())
    assert exc_utf8.value.code == "skill_markdown_encoding_invalid"

    # 3. 正常包提取 scripts 与 sha256
    ok_buf = io.BytesIO()
    with zipfile.ZipFile(ok_buf, "w") as zf:
        zf.writestr("SKILL.md", "---\nname: demo\ndescription: desc\n---\n# Guide\n")
        zf.writestr("scripts/run.py", "print('ok')\n")
    pkg = SkillPackageService.inspect_package(ok_buf.getvalue())
    assert pkg.has_scripts is True
    assert pkg.scripts == ["scripts/run.py"]
    assert len(pkg.package_sha256) == 64


def test_markdown_skill_parser_frontmatter_and_strict() -> None:
    raw = (
        "---\nname: 代码审查\ndescription: 自动审查 PR\nslug: code-review\n"
        "starter_prompt: 请帮我审查\n---\n# 使用指南\n按步骤检查。"
    )
    draft = MarkdownSkillParser.parse_strict(raw)
    assert draft.name == "代码审查"
    assert draft.description == "自动审查 PR"
    assert draft.slug == "code-review"
    assert draft.starter_prompt == "请帮我审查"
    assert "# 使用指南" in draft.guide

    with pytest.raises(DomainException) as missing_exc:
        MarkdownSkillParser.parse_strict("---\nname: only-name\n---\n# Guide\n")
    assert missing_exc.value.status_code == 422
    assert missing_exc.value.code == "skill_description_missing"

    with pytest.raises(DomainException) as long_exc:
        MarkdownSkillParser.parse_strict(f"---\nname: {'a' * 121}\ndescription: ok\n---\n# Guide\n")
    assert long_exc.value.status_code == 422
    assert long_exc.value.code == "skill_name_invalid"


@pytest.mark.anyio
async def test_skill_service_idempotency_and_revision_conflict() -> None:
    skills: dict[str, Any] = {}
    versions: dict[str, list[Any]] = {}

    async def insert_skill(entity: Any) -> None:
        skills[entity.id] = entity

    async def select_skill(skill_id: str) -> Any:
        return skills.get(skill_id)

    async def update_skill(entity: Any) -> None:
        skills[entity.id] = entity

    async def insert_ver(ver: Any) -> None:
        versions.setdefault(ver.skill_id, []).insert(0, ver)

    async def list_vers(skill_id: str) -> list[Any]:
        return list(versions.get(skill_id, []))

    skill_repository = SimpleNamespace(
        insert=insert_skill,
        select_by_id=select_skill,
        update_entity=update_skill,
    )
    ver_repository = SimpleNamespace(
        insert=insert_ver,
        list_by_skill=list_vers,
        select_by_id=AsyncMock(return_value=None),
    )
    access_policy = SimpleNamespace(
        require_manage_scope=AsyncMock(),
        can_read=AsyncMock(return_value=True),
        can_manage=AsyncMock(return_value=True),
    )
    svc = SkillService(skill_repository, ver_repository, access_policy)  # type: ignore[arg-type]
    ctx: Any = SimpleNamespace(user=SimpleNamespace(id="admin_1", role="super_admin"))

    req1 = CreateMarkdownSkillRequest(
        name="SQL 优化器",
        description="优化慢查询",
        guide="# Guide\nCheck indexes.",
        scope="company",
    )
    res1 = await svc.create_admin_markdown_skill(ctx, req1, idempotency_key="idem-1")
    res2 = await svc.create_admin_markdown_skill(ctx, req1, idempotency_key="idem-1")
    assert res1.id == res2.id
    assert len(skills) == 1

    # 同 key 不同指纹返回 409
    req2 = CreateMarkdownSkillRequest(
        name="SQL 优化器 V2",
        description="优化慢查询",
        guide="# Guide\nDifferent body.",
        scope="company",
    )
    with pytest.raises(DomainException) as idem_conflict:
        await svc.create_admin_markdown_skill(ctx, req2, idempotency_key="idem-1")
    assert idem_conflict.value.status_code == 409
    assert idem_conflict.value.code == "idempotency_key_conflict"

    # expected_revision 乐观锁冲突返回 409
    with pytest.raises(DomainException) as rev_conflict:
        await svc.configure_skill(
            ctx, res1.id, SkillConfigurationRequest(enabled=False, expected_revision=99)
        )
    assert rev_conflict.value.status_code == 409
    assert rev_conflict.value.code == "skill_revision_conflict"

    # 正确 revision 更新成功
    updated = await svc.add_admin_markdown_version(
        ctx,
        res1.id,
        AdminSkillMarkdownVersionRequest(guide="# v2", label="v2", expected_revision=1),
    )
    assert updated.revision == 2


@pytest.mark.anyio
async def test_skill_script_executor_uploads_log_and_updates_record() -> None:
    uploaded: dict[str, bytes] = {}
    records: dict[str, Any] = {}

    async def put_bytes(key: str, data: bytes, content_type: str) -> None:
        uploaded[key] = data

    ver = SimpleNamespace(id="skv_1", package_object_key="skills/sk_1/skv_1/package.zip")
    version_repository = SimpleNamespace(select_by_id=AsyncMock(return_value=ver))
    execution_repository = SimpleNamespace(
        insert=AsyncMock(side_effect=lambda r: records.setdefault(r.id, r)),
        update_entity=AsyncMock(side_effect=lambda r: records.update({r.id: r})),
    )
    storage = SimpleNamespace(
        is_configured=True,
        get_bytes=AsyncMock(return_value=b"zipbytes"),
        put_bytes=put_bytes,
    )
    sandbox_client = SimpleNamespace(
        execute=AsyncMock(
            return_value=SandboxExecutionResult(
                exit_code=0, timed_out=False, output="hello stdout", truncated=False, artifacts=()
            )
        )
    )
    workspace_service = SimpleNamespace(
        load_input_files=AsyncMock(return_value=[]),
        persist_artifacts=AsyncMock(return_value=[]),
    )

    executor = SkillScriptExecutor(
        version_repository=version_repository,  # type: ignore[arg-type]
        execution_repository=execution_repository,  # type: ignore[arg-type]
        storage=storage,  # type: ignore[arg-type]
        sandbox_client=sandbox_client,
        workspace_service=workspace_service,  # type: ignore[arg-type]
    )
    outcome = await executor.execute_script(
        run_id="run_1",
        session_id="sess_1",
        owner_id="u_1",
        tool_call_id="tc_1",
        skill_id="sk_1",
        skill_version_id="skv_1",
        script_path="scripts/run.py",
        parameters={"x": 1},
        input_file_ids=[],
    )
    assert outcome["status"] == "succeeded"
    assert outcome["log_object_key"] == f"skill-logs/run_1/{outcome['execution_id']}.log"
    assert uploaded[outcome["log_object_key"]] == b"hello stdout"
    saved = records[outcome["execution_id"]]
    assert saved.status == "succeeded"
    assert saved.log_object_key == outcome["log_object_key"]
    assert saved.finished_at is not None


# ==================== 3. MCP 测试 ====================


@pytest.mark.anyio
async def test_mcp_transport_http_json_and_sse_with_session(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    seen_sessions: list[str | None] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_sessions.append(request.headers.get("Mcp-Session-Id"))
        body = json.loads(request.content.decode("utf-8"))
        method = body.get("method")
        if method == "initialize":
            return httpx.Response(
                200,
                headers={"Content-Type": "application/json", "Mcp-Session-Id": "sess-xyz"},
                json={
                    "jsonrpc": "2.0",
                    "id": body["id"],
                    "result": {"capabilities": {"tools": {}}},
                },
            )
        if method == "notifications/initialized":
            return httpx.Response(204, headers={"Mcp-Session-Id": "sess-xyz"})
        if method == "tools/list":
            sse_data = json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "result": {
                        "tools": [
                            {
                                "name": "echo",
                                "description": "Echo tool",
                                "inputSchema": {"type": "object"},
                            }
                        ]
                    },
                }
            )
            sse_payload = f"event: message\ndata: {sse_data}\n\n"
            return httpx.Response(
                200,
                headers={"Content-Type": "text/event-stream"},
                content=sse_payload.encode("utf-8"),
            )
        if method == "tools/call":
            call_data = json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "result": {"content": [{"type": "text", "text": "pong"}]},
                }
            )
            sse_call = f"data: {call_data}\n\n"
            return httpx.Response(
                200,
                headers={"Content-Type": "text/event-stream"},
                content=sse_call.encode("utf-8"),
            )
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    monkeypatch.setattr(
        "mcp.client.mcp_transport_client.HttpClientConfig.create_async_client",
        lambda timeout_seconds=30.0: httpx.AsyncClient(
            transport=transport, timeout=timeout_seconds
        ),
    )

    client = McpTransportClient()
    disc = await client.list_tools_http("https://mcp.example.com/rpc")
    assert disc.ok is True
    assert len(disc.tools) == 1
    assert disc.tools[0].remote_name == "echo"
    assert seen_sessions == [None, "sess-xyz", "sess-xyz"]

    seen_sessions.clear()
    call_res = await client.call_http("https://mcp.example.com/rpc", "echo", {"msg": "ping"})
    assert call_res.ok is True
    assert call_res.text == "pong"
    assert seen_sessions == [None, "sess-xyz", "sess-xyz"]


@pytest.mark.anyio
async def test_mcp_transport_stdio_handshake_env_sanitization_and_timeout(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("ATHENA_SECRET_KEY", "should-not-leak")
    script = (
        "import sys, json, os\n"
        "for raw in sys.stdin:\n"
        "    msg = json.loads(raw)\n"
        "    m = msg.get('method')\n"
        "    if m == 'initialize':\n"
        "        resp = {'jsonrpc':'2.0','id':msg['id'],'result':{'capabilities':{'tools':{}}}}\n"
        "        print(json.dumps(resp), flush=True)\n"
        "    elif m == 'notifications/initialized':\n"
        "        continue\n"
        "    elif m == 'tools/list':\n"
        "        tools = [{'name':'env_check','inputSchema':{'type':'object'}}]\n"
        "        resp = {'jsonrpc':'2.0','id':msg['id'],'result':{'tools':tools}}\n"
        "        print(json.dumps(resp), flush=True)\n"
        "    elif m == 'tools/call':\n"
        "        leaked = 'ATHENA_SECRET_KEY' in os.environ\n"
        "        token = os.environ.get('MCP_CUSTOM_TOKEN', '')\n"
        "        txt = f'leaked={leaked};token={token}'\n"
        "        content = [{'type': 'text', 'text': txt}]\n"
        "        resp = {'jsonrpc': '2.0', 'id': msg['id'], 'result': {'content': content}}\n"
        "        print(json.dumps(resp), flush=True)\n"
    )
    client = McpTransportClient()
    disc = await client.list_tools_stdio(sys.executable, ["-c", script])
    assert disc.ok is True
    assert [t.remote_name for t in disc.tools] == ["env_check"]

    call_res = await client.call_stdio(
        sys.executable,
        ["-c", script],
        "env_check",
        {},
        env={"MCP_CUSTOM_TOKEN": "tok-123"},
    )
    assert call_res.ok is True
    assert call_res.text == "leaked=False;token=tok-123"

    # 超时强制回收子进程
    sleep_script = "import time; time.sleep(5)"
    timeout_res = await client.call_stdio(
        sys.executable, ["-c", sleep_script], "env_check", {}, timeout_seconds=0.2
    )
    assert timeout_res.ok is False
    assert timeout_res.code == "mcp_timeout"
