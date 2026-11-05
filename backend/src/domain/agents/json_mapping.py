"""严格的 JSONB 映射解码边界。"""

from __future__ import annotations

import json
import math
from collections.abc import Mapping
from datetime import date, datetime, time
from enum import Enum
from typing import Self, TypeVar

from pydantic import BaseModel, ConfigDict, TypeAdapter, model_validator

_ValidatedModel = TypeVar("_ValidatedModel", bound="StrictJsonModel")
_AdaptedValue = TypeVar("_AdaptedValue")


def _validate_json_value(value: object, *, allow_model_scalars: bool = False) -> None:
    """递归要求传入值可无损表示为标准 JSON。"""
    if value is None or type(value) in {str, bool, int}:
        return
    if type(value) is float:
        if not math.isfinite(value):
            raise ValueError("json_mapping_non_finite_number")
        return
    if allow_model_scalars and isinstance(value, Enum):
        _validate_json_value(value.value, allow_model_scalars=True)
        return
    if allow_model_scalars and isinstance(value, (datetime, date, time)):
        return
    if isinstance(value, Mapping):
        if any(type(key) is not str for key in value):
            raise ValueError("json_mapping_object_key_must_be_string")
        for nested in value.values():
            _validate_json_value(nested, allow_model_scalars=allow_model_scalars)
        return
    if isinstance(value, list) or (allow_model_scalars and isinstance(value, tuple)):
        for nested in value:
            _validate_json_value(nested, allow_model_scalars=allow_model_scalars)
        return
    raise ValueError("json_mapping_value_not_json_compatible")


def encode_json_mapping(value: Mapping[str, object]) -> str:
    """验证 Python 映射并编码成严格 JSON 文本。

    参数：``value`` 是 JSONB 解码后得到的对象映射。
    返回：无 NaN/Infinity、非字符串键或 Python 专有对象的 JSON 文本。
    异常：``ValueError`` 表示根对象或任意嵌套值不符合 JSON 数据模型。
    """
    if not isinstance(value, Mapping) or any(type(key) is not str for key in value):
        raise ValueError("json_mapping_root_must_be_string_keyed_object")
    _validate_json_value(value)
    try:
        return json.dumps(value, allow_nan=False, ensure_ascii=False, separators=(",", ":"))
    except (TypeError, ValueError) as exc:
        raise ValueError("json_mapping_encode_failed") from exc


def validate_json_mapping(
    adapter: TypeAdapter[_AdaptedValue],
    value: Mapping[str, object],
) -> _AdaptedValue:
    """经标准 JSON 编码边界严格校验模型或判别联合。

    参数：``adapter`` 是具体 Pydantic 模型或 union 的 TypeAdapter；``value`` 是 JSONB 映射。
    返回：adapter 对应的已校验模型或联合分支。
    异常：``ValueError`` 表示映射不是合法 JSON；Pydantic ValidationError 表示模型约束失败。
    """
    return adapter.validate_json(encode_json_mapping(value))


class StrictJsonModel(BaseModel):
    """禁止额外字段、隐式类型转换和可变实例的 JSON 契约模型。"""

    model_config = ConfigDict(extra="forbid", strict=True, frozen=True)

    @classmethod
    def from_json_mapping(cls: type[_ValidatedModel], value: Mapping[str, object]) -> _ValidatedModel:
        """从 JSONB 解码映射按 JSON 语义创建严格模型。

        参数：``value`` 是 JSONB 解码得到的字段映射。
        返回：完成严格字段校验的不可变模型。
        异常：``ValueError`` 或 Pydantic ValidationError 表示 JSON 或契约无效。
        """
        return cls.model_validate_json(encode_json_mapping(value))

    @model_validator(mode="after")
    def validate_json_serializable(self) -> Self:
        """确保模型值可编码为标准 JSON，避免 NaN 被序列化为 null。"""
        _validate_json_value(self.model_dump(mode="python"), allow_model_scalars=True)
        return self


__all__ = ["StrictJsonModel", "encode_json_mapping", "validate_json_mapping"]
