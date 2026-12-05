package entity

import "testing"

func TestRunEntityTableNames(t *testing.T) {
	if (RunEntity{}).TableName() != "runs" ||
		(RunEventEntity{}).TableName() != "run_events" ||
		(RunToolCallEntity{}).TableName() != "run_tool_calls" ||
		(RunInputRequestEntity{}).TableName() != "run_input_requests" ||
		(RunRequestEntity{}).TableName() != "run_requests" ||
		(SessionContextSummaryEntity{}).TableName() != "session_context_summaries" ||
		(RunReasoningRoundEntity{}).TableName() != "run_reasoning_rounds" {
		t.Fatal("unexpected table name")
	}
}
