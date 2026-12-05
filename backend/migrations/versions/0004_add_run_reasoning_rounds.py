"""新增 run_reasoning_rounds 表，按轮次持久化主 Run 的 LLM 思考过程。"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0004_add_run_reasoning_rounds"
down_revision: str | None = "0003_add_tool_call_approval_hash"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    """创建 run_reasoning_rounds 表并随 runs 级联删除。"""
    op.create_table(
        "run_reasoning_rounds",
        sa.Column(
            "run_id",
            sa.String(length=128),
            sa.ForeignKey("runs.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("round_no", sa.Integer(), nullable=False),
        sa.Column("text", sa.Text(), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False),
        sa.CheckConstraint("round_no > 0", name="ck_run_reasoning_rounds_round_no_positive"),
        sa.PrimaryKeyConstraint("run_id", "round_no"),
    )


def downgrade() -> None:
    """删除 run_reasoning_rounds 表。"""
    op.drop_table("run_reasoning_rounds")
