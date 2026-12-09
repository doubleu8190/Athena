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
	if maxRequests < 1 {
		maxRequests = 1
	}
	if maxBytes < 1024 {
		maxBytes = 1024
	}
	return &AdmissionController{
		maxRequests: maxRequests,
		maxBytes:    maxBytes,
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
	if a.inflightRequests > a.peakRequests {
		a.peakRequests = a.inflightRequests
	}
	if a.inflightBytes > a.peakBytes {
		a.peakBytes = a.inflightBytes
	}
	a.syncMetricsLocked()

	return &AdmissionLease{
		ctrl:     a,
		reserved: reserve,
	}, nil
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
type AdmissionLease struct {
	ctrl     *AdmissionController
	mu       sync.Mutex
	reserved int64
	released bool
}

func (l *AdmissionLease) Adjust(delta int64) error {
	if l == nil || delta <= 0 {
		return nil
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.released {
		return nil
	}

	l.ctrl.mu.Lock()
	defer l.ctrl.mu.Unlock()
	if l.ctrl.inflightBytes+delta > l.ctrl.maxBytes {
		return ErrBusy
	}
	l.ctrl.inflightBytes += delta
	if l.ctrl.inflightBytes > l.ctrl.peakBytes {
		l.ctrl.peakBytes = l.ctrl.inflightBytes
	}
	l.reserved += delta
	l.ctrl.syncMetricsLocked()
	return nil
}

func (l *AdmissionLease) Release() {
	if l == nil {
		return
	}
	l.mu.Lock()
	if l.released {
		l.mu.Unlock()
		return
	}
	l.released = true
	reserved := l.reserved
	l.reserved = 0
	l.mu.Unlock()

	l.ctrl.mu.Lock()
	l.ctrl.inflightRequests--
	l.ctrl.inflightBytes -= reserved
	if l.ctrl.inflightRequests < 0 {
		l.ctrl.inflightRequests = 0
	}
	if l.ctrl.inflightBytes < 0 {
		l.ctrl.inflightBytes = 0
	}
	l.ctrl.syncMetricsLocked()
	l.ctrl.mu.Unlock()
}

func (l *AdmissionLease) WrapBody(r io.ReadCloser) io.ReadCloser {
	if l == nil {
		return r
	}
	return &budgetReader{
		r:     r,
		lease: l,
	}
}

type budgetReader struct {
	r         io.ReadCloser
	lease     *AdmissionLease
	bytesRead int64
}

func (b *budgetReader) Close() error {
	return b.r.Close()
}

func (b *budgetReader) Read(p []byte) (int, error) {
	n, err := b.r.Read(p)
	if n > 0 {
		b.bytesRead += int64(n)
		b.lease.mu.Lock()
		reserved := b.lease.reserved
		b.lease.mu.Unlock()
		if b.bytesRead > reserved {
			if adjErr := b.lease.Adjust(b.bytesRead - reserved); adjErr != nil {
				return n, adjErr
			}
		}
	}
	return n, err
}
