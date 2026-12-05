"""为 skills 表增加 name 与 description 列，持久化中文技能名称与描述。"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0005_add_skill_name_description"
down_revision: str | None = "0004_add_run_reasoning_rounds"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    """为 skills 表新增 name 与 description 列，避免纯中文名称在重载后回退为 slug。"""
    op.add_column(
        "skills",
        sa.Column("name", sa.String(length=120), nullable=False, server_default=""),
    )
    op.add_column(
        "skills",
        sa.Column("description", sa.String(length=2000), nullable=False, server_default=""),
    )


def downgrade() -> None:
    """回滚 skills.name 与 skills.description 列。"""
    op.drop_column("skills", "description")
    op.drop_column("skills", "name")
