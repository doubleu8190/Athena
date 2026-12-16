from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_recruitment.evals.scenarios import (
    EVAL_DIR,
    initialize_state,
    load_scenarios,
    unchanged_checks,
    verify_business_state,
    verify_result,
    verify_rows,
)
from mcp_servers.enterprise_recruitment.tests.test_stdio_protocol import _run_stdio_session


class AgentEvalScenariosTest(unittest.TestCase):
    def test_dataset_cases_against_recruitment_stdio(self) -> None:
        dataset = json.loads((EVAL_DIR / "dataset.json").read_text(encoding="utf-8"))
        scenarios = load_scenarios()
        self.assertEqual(dataset["schema_version"], "1.0")
        self.assertEqual([case["case_key"] for case in dataset["cases"]], list(scenarios))
        for case in dataset["cases"]:
            case_key = case["case_key"]
            scenario = scenarios[case_key]
            with self.subTest(case_key=case_key), tempfile.TemporaryDirectory() as directory:
                self.assertNotEqual(scenario["profile"], "sim_admin")
                self.assertFalse(case["tool_mocks"])
                db_path = Path(directory) / "recruitment.db"
                initialize_state(db_path, scenario["advance_hours"])
                verify_rows(db_path, scenario["before"])
                unchanged = unchanged_checks(db_path, scenario)
                calls = scenario["calls"]
                turn_numbers = [call["turn"] for call in calls]
                self.assertEqual(turn_numbers, sorted(turn_numbers))
                self.assertEqual(set(turn_numbers), set(range(1, len(case["turns"]) + 1)))
                requests = [{"jsonrpc": "2.0", "id": 0, "method": "tools/list", "params": {}}]
                for index, call in enumerate(calls, start=1):
                    requests.append({
                        "jsonrpc": "2.0",
                        "id": index,
                        "method": "tools/call",
                        "params": {
                            "name": call["tool"],
                            "arguments": {**call["arguments"], "operator_id": scenario["operator_id"]},
                        },
                    })
                responses, _ = _run_stdio_session(
                    scenario["profile"], db_path, requests, bound_operator=scenario["operator_id"]
                )
                self.assertEqual([response["id"] for response in responses], list(range(len(requests))))
                discovered = {tool["name"] for tool in responses[0]["result"]["tools"]}
                self.assertLessEqual({call["tool"] for call in calls}, discovered)
                for expected, response in zip(calls, responses[1:], strict=True):
                    result = response["result"]
                    payload = json.loads(result["content"][0]["text"])
                    verify_result(expected, payload, is_error=result.get("isError", False))
                verify_business_state(db_path, scenario, unchanged)
