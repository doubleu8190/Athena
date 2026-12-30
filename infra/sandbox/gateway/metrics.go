package main

import (
	"fmt"
	"strings"
	"sync/atomic"
)

var requestOutcomes = [...]string{
	"ok",
	"busy",
	"invalid",
	"timeout",
	"oom",
	"staging_failed",
	"runtime_unavailable",
	"error",
	"replay",
	"conflict",
}

// GatewayMetrics holds atomic gauges and counters for sandbox gateway observability.
type GatewayMetrics struct {
	inflightRequests    atomic.Int64
	inflightBytes       atomic.Int64
	activeContainers    atomic.Int64
	requestsByOutcome   [len(requestOutcomes)]atomic.Int64
	removeFailures             atomic.Int64
	orphansRemoved             atomic.Int64
	orphansRemoveFailed        atomic.Int64
	logLimitKills              atomic.Int64
	idempotencyPersistFailures atomic.Int64
}

func NewGatewayMetrics() *GatewayMetrics {
	return &GatewayMetrics{}
}

func (m *GatewayMetrics) IncOutcome(outcome string) {
	if m == nil {
		return
	}
	for i, name := range requestOutcomes {
		if name == outcome {
			m.requestsByOutcome[i].Add(1)
			return
		}
	}
	m.requestsByOutcome[len(requestOutcomes)-1].Add(1) // "error"
}

func (m *GatewayMetrics) IncIdempotencyPersistFailure() {
	if m == nil {
		return
	}
	m.idempotencyPersistFailures.Add(1)
}

func (m *GatewayMetrics) RenderPrometheus() string {
	var b strings.Builder
	writeMetric := func(name, typ, help string, val int64) {
		fmt.Fprintf(&b, "# HELP %s %s\n# TYPE %s %s\n%s %d\n", name, help, name, typ, name, val)
	}

	writeMetric("sandbox_inflight_requests", "gauge", "Current number of admitted inflight HTTP requests.", m.inflightRequests.Load())
	writeMetric("sandbox_inflight_bytes", "gauge", "Current reserved inflight request body bytes.", m.inflightBytes.Load())
	writeMetric("sandbox_active_containers", "gauge", "Current number of active sandbox containers holding execution slots.", m.activeContainers.Load())

	b.WriteString("# HELP sandbox_requests_total Total sandbox execution requests by outcome.\n")
	b.WriteString("# TYPE sandbox_requests_total counter\n")
	for i, name := range requestOutcomes {
		fmt.Fprintf(&b, "sandbox_requests_total{outcome=%q} %d\n", name, m.requestsByOutcome[i].Load())
	}

	writeMetric("sandbox_container_remove_failures_total", "counter", "Total failed container removal attempts after retries.", m.removeFailures.Load())
	writeMetric("sandbox_orphans_removed_total", "counter", "Total orphan sandbox containers removed by GC.", m.orphansRemoved.Load())
	writeMetric("sandbox_orphans_remove_failed_total", "counter", "Total failed orphan container removal attempts during GC.", m.orphansRemoveFailed.Load())
	writeMetric("sandbox_log_limit_kills_total", "counter", "Total containers killed for exceeding log stream byte budget.", m.logLimitKills.Load())
	writeMetric("sandbox_idempotency_persist_failures_total", "counter", "Total failed attempts to persist sandbox idempotency records.", m.idempotencyPersistFailures.Load())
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
