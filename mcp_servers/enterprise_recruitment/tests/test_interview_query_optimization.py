"""连接复用、面试官关联表迁移与面试排期查询优化的集成测试。"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import threading
import unittest
from contextlib import closing
from pathlib import Path

from mcp_servers.enterprise_recruitment.db import (
    BASELINE_CLOCK_ISO,
    RecruitmentDB,
    replace_interview_interviewers,
)
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.interview_service import (
    InterviewService,
    check_interview_rounds_complete,
)


class RecruitmentDBConnectionTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "connection_state.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()

    def tearDown(self) -> None:
        self.db.close()
        self._tmpdir.cleanup()

    def test_thread_connection_is_reused_with_per_connection_pragmas(self) -> None:
        with self.db.read_connection() as first:
            first_id = id(first)
            self.assertEqual(first.execute("PRAGMA busy_timeout").fetchone()[0], 5000)
            self.assertEqual(first.execute("PRAGMA foreign_keys").fetchone()[0], 1)
            self.assertEqual(first.execute("PRAGMA synchronous").fetchone()[0], 1)
            self.assertEqual(
                str(first.execute("PRAGMA journal_mode").fetchone()[0]).lower(), "wal"
            )
        for _ in range(5):
            with self.db.read_connection() as conn:
                self.assertEqual(id(conn), first_id)
                self.assertEqual(conn.execute("PRAGMA busy_timeout").fetchone()[0], 5000)
                self.assertEqual(conn.execute("PRAGMA foreign_keys").fetchone()[0], 1)
        with self.db.write_transaction() as conn:
            self.assertEqual(id(conn), first_id)
            conn.execute(
                "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                ("changed-in-reused-connection",),
            )
        with self.db.read_connection() as conn:
            self.assertEqual(id(conn), first_id)
            value = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()[0]
            self.assertEqual(value, "changed-in-reused-connection")

    def test_failed_write_rolls_back_without_leaving_transaction_residue(self) -> None:
        with self.assertRaises(RuntimeError):
            with self.db.write_transaction() as conn:
                conn.execute(
                    "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                    ("dirty-value",),
                )
                raise RuntimeError("forced failure")
        with self.db.read_connection() as conn:
            self.assertFalse(conn.in_transaction)
            value = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()[0]
            self.assertEqual(value, BASELINE_CLOCK_ISO)
            conn.execute("BEGIN")
            self.assertTrue(conn.in_transaction)
        with self.db.read_connection() as conn:
            self.assertFalse(conn.in_transaction)
            conn.execute(
                "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                ("committed-after-rollback",),
            )
        with self.db.read_connection() as conn:
            value = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()[0]
            self.assertEqual(value, "committed-after-rollback")

    def test_reset_and_deleted_path_do_not_reuse_stale_connection(self) -> None:
        with self.db.read_connection() as conn:
            old_conn_id = id(conn)
            conn.execute(
                "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                ("before-reset",),
            )
        self.db.reset_to_baseline()
        with self.db.read_connection() as conn:
            self.assertNotEqual(id(conn), old_conn_id)
            value = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()[0]
            self.assertEqual(value, BASELINE_CLOCK_ISO)
            deleted_conn_id = id(conn)
            conn.execute(
                "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                ("before-delete",),
            )
        for suffix in ("", "-wal", "-shm"):
            Path(f"{self.db_path}{suffix}").unlink(missing_ok=True)
        with self.db.read_connection() as conn:
            self.assertNotEqual(id(conn), deleted_conn_id)
            value = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()[0]
            self.assertEqual(value, BASELINE_CLOCK_ISO)
            count = conn.execute("SELECT COUNT(*) FROM interviews").fetchone()[0]
            self.assertEqual(count, 10)

    def test_worker_thread_uses_separate_connection_and_refreshes_after_reset(self) -> None:
        with self.db.read_connection() as main_conn:
            main_conn_id = id(main_conn)
        started = threading.Event()
        release = threading.Event()
        observed: dict[str, object] = {}

        def worker() -> None:
            try:
                with self.db.read_connection() as conn:
                    observed["first_value"] = conn.execute(
                        "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
                    ).fetchone()[0]
                started.set()
                release.wait(5.0)
                with self.db.read_connection() as conn:
                    observed["second_value"] = conn.execute(
                        "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
                    ).fetchone()[0]
            except BaseException as exc:  # pragma: no cover - 测试失败时暴露异常
                observed["error"] = exc
            finally:
                self.db.close()

        thread = threading.Thread(target=worker)
        thread.start()
        self.assertTrue(started.wait(5.0))
        self.assertEqual(observed["first_value"], BASELINE_CLOCK_ISO)
        with self.db.write_transaction() as conn:
            conn.execute(
                "UPDATE system_meta SET value = ? WHERE key = 'last_job_run_iso'",
                ("old-file-mutation",),
            )
        self.db.reset_to_baseline()
        release.set()
        thread.join(5.0)
        self.assertFalse(thread.is_alive())
        self.assertNotIn("error", observed)
        self.assertEqual(observed["second_value"], BASELINE_CLOCK_ISO)
        with self.db.read_connection() as conn:
            self.assertNotEqual(id(conn), main_conn_id)

    def test_dump_snapshot_remains_28_business_tables(self) -> None:
        snapshot = self.db.dump_snapshot()
        self.assertEqual(snapshot["table_count"], 28)
        self.assertEqual(len(snapshot["tables"]), 28)
        self.assertNotIn("interview_interviewers", snapshot["tables"])


class InterviewAssociationAndMigrationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "interview_state.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()
        self.iv = InterviewService(self.db)

    def tearDown(self) -> None:
        self.db.close()
        self._tmpdir.cleanup()

    def test_baseline_seeds_interviewer_associations_and_index(self) -> None:
        with self.db.read_connection() as conn:
            expected: set[tuple[str, str]] = set()
            for row in conn.execute(
                "SELECT interview_id, interviewer_ids_json FROM interviews"
            ).fetchall():
                for emp_id in json.loads(row[1]):
                    expected.add((row[0], emp_id))
            actual = {
                (row[0], row[1])
                for row in conn.execute(
                    "SELECT interview_id, interviewer_id FROM interview_interviewers"
                ).fetchall()
            }
            self.assertEqual(actual, expected)
            index_names = {
                row[1] for row in conn.execute("PRAGMA index_list('interview_interviewers')").fetchall()
            }
            self.assertIn("idx_interview_interviewers_interviewer", index_names)
            index_columns = [
                row[2]
                for row in conn.execute(
                    "PRAGMA index_info('idx_interview_interviewers_interviewer')"
                ).fetchall()
            ]
            self.assertEqual(index_columns, ["interviewer_id", "interview_id"])

    def test_schedule_and_reschedule_keep_association_in_sync(self) -> None:
        scheduled = self.iv.rec_schedule_interview(
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-015",
            round_type="TECH_1",
            interviewer_ids=["QL0107", "QL0110"],
            start_at="2026-11-26T10:00:00+08:00",
            end_at="2026-11-26T11:00:00+08:00",
        )
        interview_id = scheduled["interview"]["interview_id"]
        self.assertEqual(scheduled["interview"]["interviewer_ids"], ["QL0107", "QL0110"])
        with self.db.read_connection() as conn:
            rows = conn.execute(
                "SELECT interviewer_id FROM interview_interviewers "
                "WHERE interview_id = ? ORDER BY interviewer_id",
                (interview_id,),
            ).fetchall()
            self.assertEqual([r[0] for r in rows], ["QL0107", "QL0110"])
            json_ids = json.loads(
                conn.execute(
                    "SELECT interviewer_ids_json FROM interviews WHERE interview_id = ?",
                    (interview_id,),
                ).fetchone()[0]
            )
            self.assertEqual(json_ids, ["QL0107", "QL0110"])

        rescheduled = self.iv.rec_schedule_interview(
            operator_id="QL0604",
            action="RESCHEDULE",
            interview_id=interview_id,
            interviewer_ids=["QL0107"],
            start_at="2026-12-01T10:00:00+08:00",
            end_at="2026-12-01T11:00:00+08:00",
        )
        self.assertEqual(rescheduled["interview"]["interviewer_ids"], ["QL0107"])
        with self.db.read_connection() as conn:
            rows = conn.execute(
                "SELECT interviewer_id FROM interview_interviewers WHERE interview_id = ?",
                (interview_id,),
            ).fetchall()
            self.assertEqual([r[0] for r in rows], ["QL0107"])
            json_ids = json.loads(
                conn.execute(
                    "SELECT interviewer_ids_json FROM interviews WHERE interview_id = ?",
                    (interview_id,),
                ).fetchone()[0]
            )
            self.assertEqual(json_ids, ["QL0107"])
        my_views = self.iv.iv_list_my_interviews(operator_id="QL0110")
        self.assertNotIn(interview_id, [item["interview_id"] for item in my_views["items"]])
        my_views = self.iv.iv_list_my_interviews(operator_id="QL0107")
        self.assertIn(interview_id, [item["interview_id"] for item in my_views["items"]])

    def test_legacy_database_backfills_association_and_index_on_open(self) -> None:
        source_path = Path(self._tmpdir.name) / "source_state.db"
        source_db = RecruitmentDB(source_path)
        source_db.reset_to_baseline()
        source_db.close()
        legacy_path = Path(self._tmpdir.name) / "legacy_state.db"
        with closing(sqlite3.connect(str(source_path))) as source_conn:
            with closing(sqlite3.connect(str(legacy_path))) as legacy_conn:
                source_conn.backup(legacy_conn)
        with closing(sqlite3.connect(str(legacy_path))) as conn:
            conn.execute("DROP TABLE interview_interviewers")
            conn.commit()

        legacy_db = RecruitmentDB(legacy_path)
        try:
            with legacy_db.read_connection() as conn:
                table_exists = conn.execute(
                    "SELECT 1 FROM sqlite_master WHERE type = 'table' "
                    "AND name = 'interview_interviewers'"
                ).fetchone()
                self.assertIsNotNone(table_exists)
                expected: set[tuple[str, str]] = set()
                for row in conn.execute(
                    "SELECT interview_id, interviewer_ids_json FROM interviews"
                ).fetchall():
                    for emp_id in json.loads(row[1]):
                        expected.add((row[0], emp_id))
                actual = {
                    (row[0], row[1])
                    for row in conn.execute(
                        "SELECT interview_id, interviewer_id FROM interview_interviewers"
                    ).fetchall()
                }
                self.assertEqual(actual, expected)
                index_names = {
                    row[1]
                    for row in conn.execute(
                        "PRAGMA index_list('interview_interviewers')"
                    ).fetchall()
                }
                self.assertIn("idx_interview_interviewers_interviewer", index_names)
            legacy_iv = InterviewService(legacy_db)
            listed = legacy_iv.iv_list_my_interviews(operator_id="QL0106")
            self.assertEqual([item["interview_id"] for item in listed["items"]], ["IV-2026-001"])
            self.assertTrue(listed["items"][0]["my_feedback_submitted"])
        finally:
            legacy_db.close()

    def test_interviewer_membership_is_exact_not_substring(self) -> None:
        with self.db.write_transaction() as conn:
            conn.execute(
                "INSERT INTO employees (employee_id, name, email, department_id, job_title, "
                "level, roles_json, managed_department_ids_json, city, employment_status, "
                "prior_companies_json) "
                "SELECT 'QL01060', name || '嵌套', 'nested01060@athena.com', department_id, "
                "job_title, level, roles_json, managed_department_ids_json, city, "
                "employment_status, prior_companies_json "
                "FROM employees WHERE employee_id = 'QL0106'"
            )
            conn.execute(
                "INSERT INTO interviews (interview_id, application_id, round_no, round_type, "
                "mode, room_id, interviewer_ids_json, start_at, end_at, status, "
                "feedback_due_at, sla_overdue) "
                "VALUES ('IV-TEST-EXACT', 'APP-2026-015', 9, 'TECH_1', 'VIDEO', NULL, ?, "
                "'2026-12-10T10:00:00+08:00', '2026-12-10T11:00:00+08:00', 'SCHEDULED', "
                "'2026-12-11T11:00:00+08:00', 0)",
                ('["QL01060"]',),
            )
            replace_interview_interviewers(conn, "IV-TEST-EXACT", ["QL01060"])

        nested = self.iv.iv_list_my_interviews(operator_id="QL01060")
        self.assertEqual(
            [item["interview_id"] for item in nested["items"]], ["IV-TEST-EXACT"]
        )
        base = self.iv.iv_list_my_interviews(operator_id="QL0106")
        self.assertEqual([item["interview_id"] for item in base["items"]], ["IV-2026-001"])


class InterviewListAndConflictQueryTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "query_state.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()
        self.iv = InterviewService(self.db)

    def tearDown(self) -> None:
        self.db.close()
        self._tmpdir.cleanup()

    def _insert_interview(
        self,
        conn: sqlite3.Connection,
        interview_id: str,
        start_at: str,
        end_at: str,
        *,
        status: str = "SCHEDULED",
        interviewer_ids: list[str] | None = None,
        application_id: str = "APP-2026-016",
    ) -> None:
        emps = interviewer_ids or ["QL0109"]
        conn.execute(
            "INSERT INTO interviews (interview_id, application_id, round_no, round_type, "
            "mode, room_id, interviewer_ids_json, start_at, end_at, status, "
            "feedback_due_at, sla_overdue) "
            "VALUES (?, ?, 20, 'TECH_1', 'VIDEO', NULL, ?, ?, ?, ?, "
            "'2026-12-10T00:00:00+08:00', 0)",
            (interview_id, application_id, json.dumps(emps), start_at, end_at, status),
        )
        replace_interview_interviewers(conn, interview_id, emps)

    def _insert_feedback(
        self,
        conn: sqlite3.Connection,
        feedback_id: str,
        interview_id: str,
        interviewer_id: str,
        recommendation: str = "HIRE",
        application_id: str = "APP-2026-016",
    ) -> None:
        conn.execute(
            "INSERT INTO interview_feedbacks (feedback_id, interview_id, application_id, "
            "interviewer_id, recommendation, overall_score, dimension_scores_json, "
            "strengths, concerns, submitted_at) "
            "VALUES (?, ?, ?, ?, ?, 4.0, ?, '', '', "
            "'2026-11-25T23:00:00+08:00')",
            (
                feedback_id,
                interview_id,
                application_id,
                interviewer_id,
                recommendation,
                '{"coding": 4.0}',
            ),
        )

    def _prepare_day_boundary_interviews(self) -> None:
        with self.db.write_transaction() as conn:
            self._insert_interview(
                conn,
                "IV-TEST-001",
                "2026-11-25T00:00:00+08:00",
                "2026-11-25T01:00:00+08:00",
                status="SCHEDULED",
            )
            self._insert_interview(
                conn,
                "IV-TEST-002",
                "2026-11-25T23:59:59+08:00",
                "2026-11-26T00:59:59+08:00",
                status="COMPLETED",
            )
            self._insert_interview(
                conn,
                "IV-TEST-003",
                "2026-11-24T23:59:59+08:00",
                "2026-11-25T00:59:59+08:00",
            )
            self._insert_interview(
                conn,
                "IV-TEST-004",
                "2026-11-26T00:00:00+08:00",
                "2026-11-26T01:00:00+08:00",
            )
            self._insert_feedback(conn, "FB-TEST-001", "IV-TEST-002", "QL0109", "HIRE")
            self._insert_feedback(conn, "FB-TEST-002", "IV-TEST-002", "QL0106", "NO_HIRE")

    def test_list_filters_by_time_status_and_joins_feedback(self) -> None:
        self._prepare_day_boundary_interviews()
        day_items = self.iv.iv_list_my_interviews(
            operator_id="QL0109",
            date_from="2026-11-25T00:00:00+08:00",
            date_to="2026-11-25T23:59:59+08:00",
        )
        self.assertEqual(
            [item["interview_id"] for item in day_items["items"]],
            ["IV-TEST-001", "IV-TEST-002"],
        )
        self.assertEqual(day_items["total"], 2)
        by_id = {item["interview_id"]: item for item in day_items["items"]}
        self.assertFalse(by_id["IV-TEST-001"]["my_feedback_submitted"])
        self.assertTrue(by_id["IV-TEST-002"]["my_feedback_submitted"])
        self.assertEqual(by_id["IV-TEST-002"]["interviewer_ids"], ["QL0109"])
        self.assertIsInstance(by_id["IV-TEST-002"]["sla_overdue"], bool)

        completed = self.iv.iv_list_my_interviews(
            operator_id="QL0109",
            status="COMPLETED",
            date_from="2026-11-25T00:00:00+08:00",
            date_to="2026-11-25T23:59:59+08:00",
        )
        self.assertEqual(
            [item["interview_id"] for item in completed["items"]], ["IV-TEST-002"]
        )

    def test_list_time_filters_normalize_timezone_offsets(self) -> None:
        self._prepare_day_boundary_interviews()
        utc_day = self.iv.iv_list_my_interviews(
            operator_id="QL0109",
            date_from="2026-11-24T16:00:00Z",
            date_to="2026-11-25T15:59:59Z",
        )
        self.assertEqual(
            [item["interview_id"] for item in utc_day["items"]],
            ["IV-TEST-001", "IV-TEST-002"],
        )
        utc_morning = self.iv.iv_list_my_interviews(
            operator_id="QL0109",
            date_from="2026-11-25T00:00:00Z",
            date_to="2026-11-25T15:59:59Z",
        )
        self.assertEqual(
            [item["interview_id"] for item in utc_morning["items"]], ["IV-TEST-002"]
        )
        empty = self.iv.iv_list_my_interviews(
            operator_id="QL0109",
            date_from="2026-12-05T00:00:00+08:00",
            date_to="2026-12-06T00:00:00+08:00",
        )
        self.assertEqual(empty["items"], [])
        self.assertEqual(empty["total"], 0)
        self.assertTrue(empty["ok"])

    def test_list_rejects_invalid_or_reversed_time_range(self) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            self.iv.iv_list_my_interviews(
                operator_id="QL0109", date_from="not-a-timestamp"
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)
        with self.assertRaises(RecruitmentError) as ctx:
            self.iv.iv_list_my_interviews(
                operator_id="QL0109",
                date_from="2026-11-26T00:00:00+08:00",
                date_to="2026-11-25T00:00:00+08:00",
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)

    def test_schedule_normalizes_timezone_and_persists_canonical_time(self) -> None:
        scheduled = self.iv.rec_schedule_interview(
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-015",
            round_type="TECH_1",
            interviewer_ids=["QL0107"],
            start_at="2026-11-26T02:00:00Z",
            end_at="2026-11-26T03:00:00Z",
        )
        interview = scheduled["interview"]
        self.assertEqual(interview["start_at"], "2026-11-26T10:00:00+08:00")
        self.assertEqual(interview["end_at"], "2026-11-26T11:00:00+08:00")
        with self.db.read_connection() as conn:
            slot = conn.execute(
                "SELECT status, booked_interview_id FROM interviewer_slots "
                "WHERE interviewer_id = 'QL0107' AND start_at = '2026-11-26T10:00:00+08:00'"
            ).fetchone()
            self.assertEqual(slot["status"], "BOOKED")
            self.assertEqual(slot["booked_interview_id"], interview["interview_id"])

        with self.assertRaises(RecruitmentError) as ctx:
            self.iv.rec_schedule_interview(
                operator_id="QL0604",
                action="SCHEDULE",
                application_id="APP-2026-014",
                round_type="TECH_1",
                interviewer_ids=["QL0107"],
                start_at="2026-11-26T02:30:00Z",
                end_at="2026-11-26T03:30:00Z",
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.SCHEDULE_CONFLICT)

        listed = self.iv.iv_list_my_interviews(
            operator_id="QL0107",
            date_from="2026-11-26T00:00:00Z",
            date_to="2026-11-26T15:59:59Z",
        )
        self.assertEqual(
            [item["interview_id"] for item in listed["items"]],
            [interview["interview_id"]],
        )

    def test_conflict_of_interest_batch_checks_missing_interviewer(self) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            self.iv.rec_schedule_interview(
                operator_id="QL0604",
                action="SCHEDULE",
                application_id="APP-2026-015",
                round_type="TECH_1",
                interviewer_ids=["QL0107", "NO-SUCH-EMP"],
                start_at="2026-11-26T10:00:00+08:00",
                end_at="2026-11-26T11:00:00+08:00",
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.NOT_FOUND)
        self.assertIn("NO-SUCH-EMP", ctx.exception.message)

    def test_slot_time_filter_normalizes_timezone_and_validation(self) -> None:
        slot = self.iv.iv_manage_availability_slots(
            operator_id="QL0107",
            action="ADD",
            start_at="2026-12-15T02:00:00Z",
            end_at="2026-12-15T03:00:00Z",
        )
        self.assertEqual(slot["slot"]["start_at"], "2026-12-15T10:00:00+08:00")
        self.assertEqual(slot["slot"]["end_at"], "2026-12-15T11:00:00+08:00")
        found = self.iv.rec_schedule_interview(
            operator_id="QL0604",
            action="FIND_SLOTS",
            interviewer_ids=["QL0107"],
            start_at="2026-12-15T09:00:00+08:00",
            end_at="2026-12-15T12:00:00+08:00",
        )
        self.assertEqual(
            [item["slot_id"] for item in found["available_slots"]],
            [slot["slot"]["slot_id"]],
        )
        with self.assertRaises(RecruitmentError) as ctx:
            self.iv.rec_schedule_interview(
                operator_id="QL0604",
                action="FIND_SLOTS",
                interviewer_ids=["QL0107"],
                start_at="2026-12-15T12:00:00+08:00",
                end_at="2026-12-15T10:00:00+08:00",
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)

    def test_rounds_completion_batches_rounds_and_feedbacks(self) -> None:
        with self.db.read_connection() as conn:
            ok, detail = check_interview_rounds_complete(conn, "APP-2026-005")
        self.assertTrue(ok)
        self.assertEqual(detail["missing_rounds"], [])
        self.assertEqual(detail["negative_or_unrated_rounds"], [])

        with self.db.read_connection() as conn:
            ok_empty, empty_detail = check_interview_rounds_complete(conn, "APP-2026-001")
        self.assertFalse(ok_empty)
        self.assertEqual(
            empty_detail["missing_rounds"],
            ["TECH_1", "TECH_2", "HM_FINAL", "HR_FINAL"],
        )
        self.assertEqual(empty_detail["negative_or_unrated_rounds"], [])

        with self.db.write_transaction() as conn:
            self._insert_interview(
                conn,
                "IV-TEST-ROUND",
                "2026-11-17T10:00:00+08:00",
                "2026-11-17T11:00:00+08:00",
                status="COMPLETED",
                interviewer_ids=["QL0110"],
                application_id="APP-2026-023",
            )
            self._insert_feedback(
                conn,
                "FB-TEST-ROUND",
                "IV-TEST-ROUND",
                "QL0110",
                "NO_HIRE",
                application_id="APP-2026-023",
            )
        with self.db.read_connection() as conn:
            ok_negative, negative_detail = check_interview_rounds_complete(
                conn, "APP-2026-023"
            )
        self.assertFalse(ok_negative)
        self.assertIn("TECH_1", negative_detail["negative_or_unrated_rounds"])

        with self.assertRaises(RecruitmentError) as ctx:
            with self.db.read_connection() as conn:
                check_interview_rounds_complete(conn, "APP-NOT-EXISTS")
        self.assertEqual(ctx.exception.error_code, ErrorCode.NOT_FOUND)


if __name__ == "__main__":
    unittest.main()
