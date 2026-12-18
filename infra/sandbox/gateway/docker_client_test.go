package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"sync"
	"testing"
	"time"
)

type closeTrackingBody struct {
	closed chan struct{}
	once   sync.Once
}

func (b *closeTrackingBody) Read([]byte) (int, error) {
	return 0, io.EOF
}

func (b *closeTrackingBody) Close() error {
	b.once.Do(func() { close(b.closed) })
	return nil
}

func TestAttachContainerClosesLateResponseBodyWhenHandshakeTimesOut(t *testing.T) {
	body := &closeTrackingBody{closed: make(chan struct{})}
	release := make(chan struct{})
	client := &HTTPDDockerClient{
		baseURL: "http://docker.mock",
		httpClient: &http.Client{
			Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
				<-release
				return &http.Response{StatusCode: http.StatusOK, Body: body, Request: req}, nil
			}),
		},
	}
	go func() {
		time.Sleep(80 * time.Millisecond)
		close(release)
	}()

	stream, err := client.AttachContainer(context.Background(), "ctr_test_1", 30*time.Millisecond)
	if !errors.Is(err, ErrDockerUnavailable) {
		t.Fatalf("expected attach handshake timeout error, got %v", err)
	}
	if stream != nil {
		t.Fatalf("expected nil attach stream on handshake timeout")
	}

	select {
	case <-body.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("expected late attach response body to be closed after handshake timeout")
	}
}

func TestAttachContainerClosesLateResponseBodyWhenContextIsCanceled(t *testing.T) {
	body := &closeTrackingBody{closed: make(chan struct{})}
	release := make(chan struct{})
	client := &HTTPDDockerClient{
		baseURL: "http://docker.mock",
		httpClient: &http.Client{
			Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
				<-release
				return &http.Response{StatusCode: http.StatusOK, Body: body, Request: req}, nil
			}),
		},
	}

	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		time.Sleep(30 * time.Millisecond)
		cancel()
		time.Sleep(50 * time.Millisecond)
		close(release)
	}()

	stream, err := client.AttachContainer(ctx, "ctr_test_1", time.Second)
	if !errors.Is(err, ErrDockerUnavailable) {
		t.Fatalf("expected attach canceled error, got %v", err)
	}
	if stream != nil {
		t.Fatalf("expected nil attach stream on context cancellation")
	}

	select {
	case <-body.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("expected late attach response body to be closed after context cancellation")
	}
}
