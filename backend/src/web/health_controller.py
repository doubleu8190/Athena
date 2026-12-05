"""进程存活检查端点（对应 com.athena.web.HealthController）。"""

from __future__ import annotations

from fastapi import APIRouter

router = APIRouter(tags=["health"])


@router.get("/health")
async def check_health() -> dict[str, str]:
    """进程存活探针（不代表外部依赖已就绪）。"""
    return {"status": "ok"}
