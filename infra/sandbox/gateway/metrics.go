package main

import (
	"fmt"
	"strings"
	"sync/atomic"
)

// GatewayMetrics holds atomic gauges and counters for sandbox gateway observability.
type GatewayMetrics struct {
	inflightRequests           atomic.Int64
	inflightBytes              atomic.Int64
	activeContainers           atomic.Int64
	requestsOK                 atomic.Int64
	requestsBusy               atomic.Int64
	requestsInvalid            atomic.Int64
	requestsTimeout            atomic.Int64
	requestsOOM                atomic.Int64
	requestsStagingFailed      atomic.Int64
	requestsRuntimeUnavailable atomic.Int64
	requestsError              atomic.Int64
	removeFailures             atomic.Int64
	orphansRemoved             atomic.Int64
	orphansRemoveFailed        atomic.Int64
	logLimitKills              atomic.Int64
}

func NewGatewayMetrics() *GatewayMetrics {
	return &GatewayMetrics{}
}

func (m *GatewayMetrics) IncOutcome(outcome string) {
	if m == nil {
		return
	}
	switch outcome {
	case "ok":
		m.requestsOK.Add(1)
	case "busy":
		m.requestsBusy.Add(1)
	case "invalid":
		m.requestsInvalid.Add(1)
	case "timeout":
		m.requestsTimeout.Add(1)
	case "oom":
		m.requestsOOM.Add(1)
	case "staging_failed":
		m.requestsStagingFailed.Add(1)
	case "runtime_unavailable":
		m.requestsRuntimeUnavailable.Add(1)
	default:
		m.requestsError.Add(1)
	}
}

func (m *GatewayMetrics) RenderPrometheus() string {
	var b strings.Builder
	b.WriteString("# HELP sandbox_inflight_requests Current number of admitted inflight HTTP requests.\n")
	b.WriteString("# TYPE sandbox_inflight_requests gauge\n")
	fmt.Fprintf(&b, "sandbox_inflight_requests %d\n", m.inflightRequests.Load())

	b.WriteString("# HELP sandbox_inflight_bytes Current reserved inflight request body bytes.\n")
	b.WriteString("# TYPE sandbox_inflight_bytes gauge\n")
	fmt.Fprintf(&b, "sandbox_inflight_bytes %d\n", m.inflightBytes.Load())

	b.WriteString("# HELP sandbox_active_containers Current number of active sandbox containers holding execution slots.\n")
	b.WriteString("# TYPE sandbox_active_containers gauge\n")
	fmt.Fprintf(&b, "sandbox_active_containers %d\n", m.activeContainers.Load())

	b.WriteString("# HELP sandbox_requests_total Total sandbox execution requests by outcome.\n")
	b.WriteString("# TYPE sandbox_requests_total counter\n")
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"ok\"} %d\n", m.requestsOK.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"busy\"} %d\n", m.requestsBusy.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"invalid\"} %d\n", m.requestsInvalid.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"timeout\"} %d\n", m.requestsTimeout.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"oom\"} %d\n", m.requestsOOM.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"staging_failed\"} %d\n", m.requestsStagingFailed.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"runtime_unavailable\"} %d\n", m.requestsRuntimeUnavailable.Load())
	fmt.Fprintf(&b, "sandbox_requests_total{outcome=\"error\"} %d\n", m.requestsError.Load())

	b.WriteString("# HELP sandbox_container_remove_failures_total Total failed container removal attempts after retries.\n")
	b.WriteString("# TYPE sandbox_container_remove_failures_total counter\n")
	fmt.Fprintf(&b, "sandbox_container_remove_failures_total %d\n", m.removeFailures.Load())

	b.WriteString("# HELP sandbox_orphans_removed_total Total orphan sandbox containers removed by GC.\n")
	b.WriteString("# TYPE sandbox_orphans_removed_total counter\n")
	fmt.Fprintf(&b, "sandbox_orphans_removed_total %d\n", m.orphansRemoved.Load())

	b.WriteString("# HELP sandbox_orphans_remove_failed_total Total failed orphan container removal attempts during GC.\n")
	b.WriteString("# TYPE sandbox_orphans_remove_failed_total counter\n")
	fmt.Fprintf(&b, "sandbox_orphans_remove_failed_total %d\n", m.orphansRemoveFailed.Load())

	b.WriteString("# HELP sandbox_log_limit_kills_total Total containers killed for exceeding log stream byte budget.\n")
	b.WriteString("# TYPE sandbox_log_limit_kills_total counter\n")
	fmt.Fprintf(&b, "sandbox_log_limit_kills_total %d\n", m.logLimitKills.Load())
	return b.String()
}

type execTimings struct {
	queueMs       int64
	createMs      int64
	putMs         int64
	attachMs      int64
	startMs       int64
	runMs         int64
	collectMs     int64
	removeMs      int64
	totalMs       int64
	tarBytes      int
	logBytes      int64
	artifactCount int
}
