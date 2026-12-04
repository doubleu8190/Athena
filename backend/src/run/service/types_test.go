package run_test

import (
	run "athena-golang/src/run/service"
	"strings"
	"testing"
)

func TestRunStatusAndSSEFormat(t *testing.T) {
	if !run.IsTerminalOrWaiting(run.StatusCompleted) || !run.IsTerminalOrWaiting(run.StatusWaitingForApproval) {
		t.Fatal("expected completed and waiting_for_approval to be terminal/waiting")
	}
	if run.IsTerminalOrWaiting(run.StatusRunning) || run.IsTerminalOrWaiting(run.StatusQueued) {
		t.Fatal("running/queued must not be terminal/waiting")
	}
	if !run.IsActiveRunStatus(run.StatusRunning) || run.IsActiveRunStatus(run.StatusCompleted) {
		t.Fatal("unexpected run.IsActiveRunStatus")
	}

	wire, err := run.FormatSSEWire(run.RunStreamEvent{
		Type:           "text_delta",
		StreamSequence: 1,
		Payload:        map[string]string{"delta": "hello"},
	})
	if err != nil {
		t.Fatal(err)
	}
	s := string(wire)
	if !strings.Contains(s, "event: text_delta\nid: 1\ndata: ") || !strings.HasSuffix(s, "\n\n") {
		t.Fatalf("unexpected wire format: %q", s)
	}

	// 超出单帧大小上限应报错
	_, err = run.FormatSSEWire(run.RunStreamEvent{
		Type:           "text_delta",
		StreamSequence: 2,
		Payload:        strings.Repeat("x", run.MaxRunSSEEventBytes+100),
	})
	if err == nil {
		t.Fatal("expected size limit error")
	}
}
