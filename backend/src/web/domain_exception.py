"""统一领域业务异常（对应 com.athena.web.DomainException）。"""

from __future__ import annotations


class DomainException(Exception):
    """映射为约定 HTTP 状态码与稳定错误码 detail 的业务异常。"""

    def __init__(
        self,
        status_code: int,
        code: str,
        *,
        field: str | None = None,
        member_path: str | None = None,
    ) -> None:
        super().__init__(code)
        self.status_code = status_code
        self.code = code
        self.field = field
        self.member_path = member_path
