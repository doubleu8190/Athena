package main

import (
	"io"
	"sync"
)

const minUnknownBodyReserve int64 = 1024 * 1024

// AdmissionController bounds inflight HTTP request count and request body bytes
// before JSON/Base64 decoding or tar packaging allocates memory.
type AdmissionController struct {
	mu               sync.Mutex
	maxRequests      int
	maxBytes         int64
	inflightRequests int
	inflightBytes    int64
	peakRequests     int
	peakBytes        int64
	metrics          *GatewayMetrics
}

func NewAdmissionController(maxRequests int, maxBytes int64, metrics *GatewayMetrics) *AdmissionController {
	return &AdmissionController{
		maxRequests: max(maxRequests, 1),
		maxBytes:    max(maxBytes, 1024),
		metrics:     metrics,
	}
}

// TryAcquire reserves an inflight request slot and initial byte budget.
// When Content-Length is unknown (< 0), it reserves a minimum floor and grows via WrapBody.
func (a *AdmissionController) TryAcquire(estimatedBytes int64) (*AdmissionLease, error) {
	reserve := estimatedBytes
	if reserve < 0 {
		reserve = min(minUnknownBodyReserve, a.maxBytes)
	}

	a.mu.Lock()
	defer a.mu.Unlock()

	if a.inflightRequests+1 > a.maxRequests || a.inflightBytes+reserve > a.maxBytes {
		return nil, ErrBusy
	}

	a.inflightRequests++
	a.inflightBytes += reserve
	a.peakRequests = max(a.peakRequests, a.inflightRequests)
	a.peakBytes = max(a.peakBytes, a.inflightBytes)
	a.syncMetricsLocked()

	return &AdmissionLease{ctrl: a, reserved: reserve}, nil
}

func (a *AdmissionController) Snapshot() (inflightReq int, inflightBytes int64, peakReq int, peakBytes int64) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.inflightRequests, a.inflightBytes, a.peakRequests, a.peakBytes
}

func (a *AdmissionController) syncMetricsLocked() {
	if a.metrics != nil {
		a.metrics.inflightRequests.Store(int64(a.inflightRequests))
		a.metrics.inflightBytes.Store(a.inflightBytes)
	}
}

// AdmissionLease represents an active inflight admission reservation.
// All fields are guarded by ctrl.mu.
type AdmissionLease struct {
	ctrl     *AdmissionController
	reserved int64
	released bool
}

func (l *AdmissionLease) ensureReserved(needed int64) error {
	if l == nil {
		return nil
	}
	l.ctrl.mu.Lock()
	defer l.ctrl.mu.Unlock()
	if l.released || needed <= l.reserved {
		return nil
	}
	delta := needed - l.reserved
	if l.ctrl.inflightBytes+delta > l.ctrl.maxBytes {
		return ErrBusy
	}
	l.ctrl.inflightBytes += delta
	l.ctrl.peakBytes = max(l.ctrl.peakBytes, l.ctrl.inflightBytes)
	l.reserved += delta
	l.ctrl.syncMetricsLocked()
	return nil
}

func (l *AdmissionLease) Release() {
	if l == nil {
		return
	}
	l.ctrl.mu.Lock()
	defer l.ctrl.mu.Unlock()
	if l.released {
		return
	}
	l.released = true
	l.ctrl.inflightRequests = max(0, l.ctrl.inflightRequests-1)
	l.ctrl.inflightBytes = max(0, l.ctrl.inflightBytes-l.reserved)
	l.reserved = 0
	l.ctrl.syncMetricsLocked()
}

func (l *AdmissionLease) WrapBody(r io.ReadCloser) io.ReadCloser {
	if l == nil {
		return r
	}
	return &budgetReader{ReadCloser: r, lease: l}
}

type budgetReader struct {
	io.ReadCloser
	lease     *AdmissionLease
	bytesRead int64
}

func (b *budgetReader) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if n > 0 {
		b.bytesRead += int64(n)
		if adjErr := b.lease.ensureReserved(b.bytesRead); adjErr != nil {
			return 0, adjErr
		}
	}
	return n, err
}
