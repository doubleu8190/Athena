"""平台通用实体 ID 生成器（对应 com.athena.common.Ids）。"""

from __future__ import annotations

import uuid


class Ids:
    """生成带前缀的唯一标识符：{prefix}_{32位小写hex}。"""

    @staticmethod
    def new_id(prefix: str | None = None) -> str:
        hex_str = uuid.uuid4().hex
        if not prefix:
            return hex_str
        return f"{prefix}_{hex_str}"
