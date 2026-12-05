"""为 run_tool_calls 增加 approved_payload_sha256 列以绑定完整代码审批哈希。"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0003_add_tool_call_approval_hash"
down_revision: str | None = "0002_add_mcp_tool_result_labels"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    """为 run_tool_calls 新增审批载荷摘要列，确保沙盒脚本审批与实际执行代码强绑定。"""
    op.add_column(
        "run_tool_calls",
        sa.Column("approved_payload_sha256", sa.String(length=64), nullable=True),
    )


def downgrade() -> None:
    """回滚 run_tool_calls.approved_payload_sha256 列。"""
    op.drop_column("run_tool_calls", "approved_payload_sha256")
