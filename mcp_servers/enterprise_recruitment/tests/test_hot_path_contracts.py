"""高并发读取路径的 SQLite 索引、迁移与到期作业契约测试。"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_recruitment import clock
from mcp_servers.enterprise_recruitment.db import RecruitmentDB


class HotPathContractsTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db = RecruitmentDB(Path(self._tmpdir.name) / "test_recruit.db")
        self.db.reset_to_baseline()

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_hot_filter_indexes_exist_and_are_restored_for_existing_state(self) -> None:
        expected = {
            "idx_offers_status_expires",
            "idx_assessments_status_deadline",
            "idx_interviews_status_sla_due",
            "idx_ownerships_status_expires",
            "idx_settlements_status_guarantee",
            "idx_referrals_status_eligible",
            "idx_audit_logs_operator_audit",
            "idx_approval_nodes_approval_step",
            "idx_settlements_application",
        }
        with self.db.read_connection() as conn:
            names = {
                row["name"]
                for row in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type = 'index'"
                ).fetchall()
            }
            self.assertTrue(expected.issubset(names))
            conn.execute("DROP INDEX idx_onboarding_handoffs_status")

        RecruitmentDB(self.db.db_path).ensure_initialized()
        with self.db.read_connection() as conn:
            restored = conn.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'index' "
                "AND name = 'idx_onboarding_handoffs_status'"
            ).fetchone()
            self.assertIsNotNone(restored)

    def test_clock_due_jobs_update_matching_rows_in_bulk(self) -> None:
        statements: list[str] = []
        with self.db.write_transaction() as conn:
            conn.set_trace_callback(statements.append)
            summary = clock.run_due_jobs(conn, "2026-11-25T09:00:00+08:00")

        self.assertIn(
            "OFR-2026-005",
            [item["offer_id"] for item in summary["expired_offers"]],
        )
        update_statements = [
            statement.strip().upper()
            for statement in statements
            if statement.lstrip().upper().startswith("UPDATE ")
        ]
        self.assertTrue(
            any(
                "TEMP._ATHENA_DUE_OFFERS" in statement
                for statement in update_statements
            )
        )
        self.assertFalse(
            any(
                "UPDATE OFFERS SET STATUS = 'EXPIRED'"
                in statement
                and "IN (SELECT OFFER_ID FROM TEMP._ATHENA_DUE_OFFERS)"
                not in statement
                for statement in update_statements
            )
        )


if __name__ == "__main__":
    unittest.main()
