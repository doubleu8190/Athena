"""统一 Web 异常处理与健康检查端点。"""

from web.domain_exception import DomainException
from web.global_exception_handler import register_exception_handlers
from web.health_controller import router as health_router

__all__ = ["DomainException", "health_router", "register_exception_handlers"]
