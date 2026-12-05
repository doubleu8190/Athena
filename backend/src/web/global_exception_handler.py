"""全局 FastAPI 异常处理器（对应 com.athena.web.GlobalExceptionHandler）。"""

from __future__ import annotations

import logging
from typing import Any

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.exc import SQLAlchemyError

from web.domain_exception import DomainException

logger = logging.getLogger(__name__)


def register_exception_handlers(app: FastAPI) -> None:
    """统一输出 {"detail": ...}，参数校验失败绝不回显原始敏感输入值。"""

    @app.exception_handler(DomainException)
    async def handle_domain_exception(_request: Request, exc: DomainException) -> JSONResponse:
        detail: Any
        if exc.field is not None or exc.member_path is not None:
            structured: dict[str, str] = {"code": exc.code}
            if exc.field is not None:
                structured["field"] = exc.field
            if exc.member_path is not None:
                structured["member_path"] = exc.member_path
            detail = structured
        else:
            detail = exc.code
        return JSONResponse(status_code=exc.status_code, content={"detail": detail})

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(
        _request: Request, exc: RequestValidationError
    ) -> JSONResponse:
        # 绝不回显原始 input 值，防止泄露管理员提交的 API Key 或密码。
        safe_errors = [
            {
                "loc": list(err.get("loc", ())),
                "msg": str(err.get("msg", "validation_error")),
                "type": str(err.get("type", "value_error")),
            }
            for err in exc.errors()
        ]
        return JSONResponse(status_code=422, content={"detail": safe_errors})

    @app.exception_handler(SQLAlchemyError)
    async def handle_database_error(request: Request, exc: SQLAlchemyError) -> JSONResponse:
        path = request.url.path
        if path == "/api/v1" or path.startswith("/api/v1/"):
            logger.error("database_unavailable path=%s", path, exc_info=exc)
            return JSONResponse(status_code=503, content={"detail": "database_unavailable"})
        raise exc
