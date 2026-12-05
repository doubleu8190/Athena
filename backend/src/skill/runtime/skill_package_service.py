"""Skill ZIP 包路径校验与安全解包服务（对应 SkillPackageService.java）。"""

from __future__ import annotations

import io
import stat
import unicodedata
import zipfile
from dataclasses import dataclass
from pathlib import PurePosixPath

from web.domain_exception import DomainException

from common.hashes import Hashes


@dataclass(frozen=True, slots=True)
class InspectedSkillPackage:
    """校验后的 Skill ZIP 包结构化元数据与文件内容。"""

    entries: dict[str, bytes]
    scripts: list[str]
    has_scripts: bool
    package_sha256: str
    guide_markdown: str


class SkillPackageService:
    """校验 Skill 压缩包成员路径、拦截符号链接与 Zip Slip 并计算包摘要。"""

    MAX_UNCOMPRESSED_BYTES = 50 * 1024 * 1024
    MAX_FILES = 200
    MAX_FILE_BYTES = 25 * 1024 * 1024
    # 单成员压缩比上限（对应 Java PER_ENTRY_MAX_RATIO）
    PER_ENTRY_MAX_RATIO = 1000.0
    _READ_CHUNK = 64 * 1024

    @staticmethod
    def validate_member_path(raw_path: str, allow_root: bool = False) -> str:
        normalized = (raw_path or "").replace("\\", "/").strip()
        if (
            not normalized
            or normalized.startswith("/")
            or "\x00" in normalized
            or ":" in normalized
        ):
            raise DomainException(422, "skill_package_path_invalid", member_path=raw_path)
        parts = PurePosixPath(normalized).parts
        if any(p in {"", ".", ".."} for p in parts):
            raise DomainException(422, "skill_package_path_invalid", member_path=raw_path)
        clean = "/".join(parts)
        if not allow_root and "/" not in clean and clean != "SKILL.md":
            raise DomainException(422, "skill_package_path_invalid", member_path=raw_path)
        return clean

    @classmethod
    def inspect_zip(cls, zip_bytes: bytes) -> dict[str, bytes]:
        """兼容入口：校验 ZIP 并返回成员路径到字节内容的映射。"""
        return cls.inspect_package(zip_bytes).entries

    @classmethod
    def inspect_package(cls, zip_bytes: bytes) -> InspectedSkillPackage:
        """完整校验 ZIP 包（防 Zip Slip、符号链接拦截、UTF-8 可读性、脚本清单与 SHA-256）。"""
        if not zip_bytes:
            raise DomainException(422, "skill_package_invalid_zip")
        try:
            zf = zipfile.ZipFile(io.BytesIO(zip_bytes))
        except zipfile.BadZipFile as exc:
            raise DomainException(422, "skill_package_invalid_zip") from exc

        entries: dict[str, bytes] = {}
        total_bytes = 0
        seen_paths: set[str] = set()
        with zf:
            for info in zf.infolist():
                # 拦截 ZIP 符号链接（Unix external_attr 高 16 位文件类型位 S_IFLNK）
                unix_mode = info.external_attr >> 16
                if stat.S_IFMT(unix_mode) == stat.S_IFLNK:
                    raise DomainException(
                        422, "skill_package_symlink_forbidden", member_path=info.filename
                    )
                if info.is_dir():
                    continue
                if len(entries) >= cls.MAX_FILES:
                    raise DomainException(422, "skill_package_too_many_files")
                path = cls.validate_member_path(info.filename, allow_root=True)
                # 忽略 macOS 元数据文件，与 Java isIgnoredMetadata 一致
                segments = path.split("/")
                if segments[0] == "__MACOSX" or any(
                    seg == ".DS_Store" or seg.startswith("._") for seg in segments
                ):
                    continue
                # 解压前先按声明大小拦截，避免压缩炸弹先占内存
                if info.file_size > cls.MAX_FILE_BYTES:
                    raise DomainException(422, "skill_file_too_large", member_path=path)
                if total_bytes + info.file_size > cls.MAX_UNCOMPRESSED_BYTES:
                    raise DomainException(422, "skill_package_too_large", member_path=path)
                if (
                    info.file_size > 0
                    and info.compress_size > 0
                    and info.file_size / info.compress_size > cls.PER_ENTRY_MAX_RATIO
                ):
                    raise DomainException(422, "skill_zip_ratio_exceeded", member_path=path)
                # NFC+小写归一化后重名检测（大小写不敏感文件系统冲突）
                folded = unicodedata.normalize("NFC", path).lower()
                if folded in seen_paths:
                    raise DomainException(422, "skill_zip_path_duplicate", member_path=path)
                seen_paths.add(folded)
                # 有界读取：声明大小可能被伪造，实际字节数同样计数
                buf = bytearray()
                with zf.open(info) as member:
                    while chunk := member.read(cls._READ_CHUNK):
                        buf.extend(chunk)
                        if len(buf) > cls.MAX_FILE_BYTES:
                            raise DomainException(422, "skill_file_too_large", member_path=path)
                        if total_bytes + len(buf) > cls.MAX_UNCOMPRESSED_BYTES:
                            raise DomainException(422, "skill_package_too_large", member_path=path)
                total_bytes += len(buf)
                entries[path] = bytes(buf)

        if "SKILL.md" not in entries:
            raise DomainException(422, "skill_md_missing")

        # 严格校验 SKILL.md 为合法 UTF-8（允许可选 UTF-8 BOM）
        raw_skill_md = entries["SKILL.md"]
        if raw_skill_md.startswith(b"\xef\xbb\xbf"):
            raw_skill_md = raw_skill_md[3:]
        try:
            guide_markdown = raw_skill_md.decode("utf-8", errors="strict")
        except UnicodeDecodeError as exc:
            raise DomainException(
                422, "skill_markdown_encoding_invalid", member_path="SKILL.md"
            ) from exc

        scripts = sorted(p for p in entries if p.startswith("scripts/"))
        return InspectedSkillPackage(
            entries=entries,
            scripts=scripts,
            has_scripts=bool(scripts),
            package_sha256=Hashes.sha256_hex(zip_bytes),
            guide_markdown=guide_markdown,
        )
