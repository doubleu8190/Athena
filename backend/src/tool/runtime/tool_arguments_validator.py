"""统一 JSON Schema 参数校验器（对应 ToolArgumentsValidator.java）。"""

from __future__ import annotations

import json
from collections.abc import Mapping, Sequence
from typing import Any

from jsonschema import Draft202012Validator


class ToolArgumentsValidator:
    """按冻结 JSON Schema 校验工具调用参数并拒绝外部 $ref 引用。"""

    MAX_ARGUMENT_BYTES = 64 * 1024
    MAX_SCHEMA_DEPTH = 32
    EXTERNAL_REF_ERROR = "Schema 包含被禁止的外部 $ref 引用，已拒绝执行。"
    _REF_KEYWORDS = frozenset({"$ref", "$dynamicRef", "$recursiveRef"})
    _SUBSCHEMA_MAP_KEYWORDS = frozenset(
        {"properties", "patternProperties", "$defs", "definitions", "dependentSchemas"}
    )

    @classmethod
    def has_external_ref(cls, schema: Mapping[str, Any] | None) -> bool:
        """递归扫描 Schema，检测是否存在非 `#/` 开头的外部 `$ref` 引用。"""
        if not schema:
            return False
        return cls._scan_schema_for_external_ref(schema, depth=0)

    @classmethod
    def _scan_schema_for_external_ref(cls, node: Any, *, depth: int) -> bool:
        if depth > cls.MAX_SCHEMA_DEPTH:
            return False
        if isinstance(node, Mapping):
            for ref_key in cls._REF_KEYWORDS:
                if ref_key in node:
                    ref_val = node[ref_key]
                    if not isinstance(ref_val, str) or not ref_val.strip().startswith("#/"):
                        return True
            for key, val in node.items():
                if key in cls._SUBSCHEMA_MAP_KEYWORDS and isinstance(val, Mapping):
                    # 属性/定义映射表的键是字段名而非 Schema 关键字，直接递归扫描其子 Schema 值
                    for subschema in val.values():
                        if cls._scan_schema_for_external_ref(subschema, depth=depth + 1):
                            return True
                elif isinstance(val, (Mapping, Sequence)) and not isinstance(
                    val, (str, bytes, bytearray)
                ):
                    if cls._scan_schema_for_external_ref(val, depth=depth + 1):
                        return True
        elif isinstance(node, Sequence) and not isinstance(node, (str, bytes, bytearray)):
            for item in node:
                if cls._scan_schema_for_external_ref(item, depth=depth + 1):
                    return True
        return False

    @classmethod
    def validate(
        cls,
        schema: Mapping[str, Any] | None,
        arguments: Mapping[str, Any] | str,
    ) -> str | None:
        if isinstance(arguments, str):
            if len(arguments.encode("utf-8")) > cls.MAX_ARGUMENT_BYTES:
                return "工具参数超过体积上限。"
            try:
                parsed = json.loads(arguments) if arguments.strip() else {}
            except json.JSONDecodeError:
                return "工具参数不是合法的 JSON 对象。"
        else:
            parsed = dict(arguments)
            if len(json.dumps(parsed, ensure_ascii=False).encode("utf-8")) > cls.MAX_ARGUMENT_BYTES:
                return "工具参数超过体积上限。"

        if not isinstance(parsed, dict):
            return "工具参数必须是 JSON 对象。"
        if not schema:
            return None
        # 编译校验器前阻断外部 $ref（http/https/file/相对路径），防止 SSRF 与本地文件读取
        if cls.has_external_ref(schema):
            return cls.EXTERNAL_REF_ERROR
        try:
            validator = Draft202012Validator(dict(schema))
            error = next(iter(validator.iter_errors(parsed)), None)
        except Exception:
            return "工具参数的 Schema 无法安全校验。"
        if error is None:
            return None
        path = ".".join(str(p) for p in error.path) or "root"
        return f"工具参数不符合 Schema（{path}）：{error.message}"
