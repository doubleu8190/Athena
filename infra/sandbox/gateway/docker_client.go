package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"
)

var (
	ErrDockerUnavailable  = errors.New("docker_unavailable")
	ErrRuntimeUnavailable = errors.New("sandbox_runtime_unavailable")
)

// DockerClient defines the minimal Docker Engine HTTP operations needed by the sandbox executor.
type DockerClient interface {
	Ping(ctx context.Context) error
	GetInfo(ctx context.Context) (DaemonInfo, error)
	CreateContainer(ctx context.Context, name string, req ContainerCreateRequest) (string, error)
	PutArchive(ctx context.Context, containerID, destPath string, tarStream io.Reader) error
	AttachContainer(ctx context.Context, containerID string, handshakeTimeout time.Duration) (io.ReadCloser, error)
	StartContainer(ctx context.Context, containerID string) error
	WaitContainer(ctx context.Context, containerID string) (int64, error)
	InspectContainer(ctx context.Context, containerID string) (ContainerInspect, error)
	KillContainer(ctx context.Context, containerID string) error
	GetLogs(ctx context.Context, containerID string, maxBytes int) (string, bool, error)
	RemoveContainer(ctx context.Context, containerID string) error
	ListSandboxContainers(ctx context.Context) ([]ContainerSummary, error)
}

type ContainerCreateRequest struct {
	Image           string              `json:"Image"`
	User            string              `json:"User"`
	WorkingDir      string              `json:"WorkingDir"`
	Tty             bool                `json:"Tty"`
	OpenStdin       bool                `json:"OpenStdin"`
	NetworkDisabled bool                `json:"NetworkDisabled"`
	Env             []string            `json:"Env"`
	Labels          map[string]string   `json:"Labels"`
	Volumes         map[string]struct{} `json:"Volumes"`
	HostConfig      HostConfig          `json:"HostConfig"`
}

type HostConfig struct {
	NetworkMode    string            `json:"NetworkMode"`
	ReadonlyRootfs bool              `json:"ReadonlyRootfs"`
	Privileged     bool              `json:"Privileged"`
	CapDrop        []string          `json:"CapDrop"`
	SecurityOpt    []string          `json:"SecurityOpt"`
	Tmpfs          map[string]string `json:"Tmpfs"`
	Memory         int64             `json:"Memory"`
	MemorySwap     int64             `json:"MemorySwap"`
	NanoCpus       int64             `json:"NanoCpus"`
	PidsLimit      int64             `json:"PidsLimit"`
	Ulimits        []Ulimit          `json:"Ulimits,omitempty"`
	Runtime        string            `json:"Runtime,omitempty"`
	Binds          []string          `json:"Binds,omitempty"`
	LogConfig      *LogConfig        `json:"LogConfig,omitempty"`
}

type LogConfig struct {
	Type   string            `json:"Type"`
	Config map[string]string `json:"Config,omitempty"`
}

type ContainerInspect struct {
	ID    string `json:"Id"`
	State struct {
		Status    string `json:"Status"`
		Running   bool   `json:"Running"`
		OOMKilled bool   `json:"OOMKilled"`
		ExitCode  int64  `json:"ExitCode"`
		Error     string `json:"Error"`
	} `json:"State"`
}

type DaemonInfo struct {
	Runtimes       map[string]json.RawMessage `json:"Runtimes"`
	DefaultRuntime string                     `json:"DefaultRuntime"`
}

type Ulimit struct {
	Name string `json:"Name"`
	Soft int64  `json:"Soft"`
	Hard int64  `json:"Hard"`
}

type ContainerSummary struct {
	ID      string            `json:"Id"`
	Created int64             `json:"Created"`
	State   string            `json:"State"`
	Labels  map[string]string `json:"Labels"`
}

type attachResult struct {
	logs             string
	logTruncated     bool
	logLimitExceeded bool
	stdoutTar        []byte
	stdoutOverflow   bool
	totalLogBytes    int64
	err              error
}

type HTTPDDockerClient struct {
	baseURL    string
	apiPrefix  string
	httpClient *http.Client
}

// NewDockerClient creates a Docker Engine HTTP client supporting tcp://, http://, and unix:// hosts.
func NewDockerClient(dockerHost, apiVersion string) (*HTTPDDockerClient, error) {
	trimmed := strings.TrimSpace(dockerHost)
	if trimmed == "" {
		trimmed = "unix:///var/run/docker.sock"
	}

	transport := &http.Transport{
		MaxIdleConns:        32,
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     60 * time.Second,
	}

	var baseURL string
	switch {
	case strings.HasPrefix(trimmed, "unix://"):
		socketPath := strings.TrimPrefix(trimmed, "unix://")
		if socketPath == "" {
			return nil, fmt.Errorf("invalid unix DOCKER_HOST: %s", dockerHost)
		}
		baseURL = "http://docker"
		dialer := &net.Dialer{Timeout: 10 * time.Second}
		transport.DialContext = func(ctx context.Context, _, _ string) (net.Conn, error) {
			return dialer.DialContext(ctx, "unix", socketPath)
		}
	case strings.HasPrefix(trimmed, "tcp://"):
		baseURL = "http://" + strings.TrimRight(strings.TrimPrefix(trimmed, "tcp://"), "/")
	case strings.HasPrefix(trimmed, "http://"), strings.HasPrefix(trimmed, "https://"):
		baseURL = strings.TrimRight(trimmed, "/")
	default:
		baseURL = "http://" + strings.TrimRight(trimmed, "/")
	}

	prefix := ""
	if v := strings.Trim(strings.TrimSpace(apiVersion), "/"); v != "" {
		prefix = "/" + v
	}

	return &HTTPDDockerClient{
		baseURL:    baseURL,
		apiPrefix:  prefix,
		httpClient: &http.Client{Transport: transport},
	}, nil
}

func (c *HTTPDDockerClient) endpoint(path string) string {
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	return c.baseURL + c.apiPrefix + path
}

func (c *HTTPDDockerClient) doRequest(
	ctx context.Context,
	method, path string,
	reqBody io.Reader,
	contentType string,
	maxRespBytes int64,
	op string,
	allowedStatuses ...int,
) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, method, c.endpoint(path), reqBody)
	if err != nil {
		return nil, err
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()

	var body []byte
	if maxRespBytes > 0 {
		body, _ = io.ReadAll(io.LimitReader(resp.Body, maxRespBytes))
	} else {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 16*1024))
	}
	if slices.Contains(allowedStatuses, resp.StatusCode) || (resp.StatusCode >= 200 && resp.StatusCode < 300) {
		return body, nil
	}
	if msg := strings.TrimSpace(string(body)); msg != "" {
		return nil, fmt.Errorf("%w: %s failed (%d): %s", ErrDockerUnavailable, op, resp.StatusCode, msg)
	}
	return nil, fmt.Errorf("%w: %s failed (%d)", ErrDockerUnavailable, op, resp.StatusCode)
}

func doJSON[T any](c *HTTPDDockerClient, ctx context.Context, method, path string, reqPayload any, maxRespBytes int64, op string) (T, error) {
	var zero T
	var reqBody io.Reader
	var contentType string
	if reqPayload != nil {
		raw, err := json.Marshal(reqPayload)
		if err != nil {
			return zero, err
		}
		reqBody = bytes.NewReader(raw)
		contentType = "application/json"
	}
	body, err := c.doRequest(ctx, method, path, reqBody, contentType, maxRespBytes, op)
	if err != nil {
		return zero, err
	}
	var out T
	if err := json.Unmarshal(body, &out); err != nil {
		return zero, fmt.Errorf("%w: invalid %s response: %v", ErrDockerUnavailable, op, err)
	}
	return out, nil
}

func (c *HTTPDDockerClient) Ping(ctx context.Context) error {
	_, err := c.doRequest(ctx, http.MethodGet, "/_ping", nil, "", 0, "ping")
	return err
}

func (c *HTTPDDockerClient) GetInfo(ctx context.Context) (DaemonInfo, error) {
	return doJSON[DaemonInfo](c, ctx, http.MethodGet, "/info", nil, 2*1024*1024, "info")
}

func (c *HTTPDDockerClient) CreateContainer(ctx context.Context, name string, spec ContainerCreateRequest) (string, error) {
	path := "/containers/create"
	if name != "" {
		path += "?name=" + url.QueryEscape(name)
	}
	out, err := doJSON[struct {
		ID string `json:"Id"`
	}](c, ctx, http.MethodPost, path, spec, 1024*1024, "create container")
	if err != nil {
		return "", err
	}
	if out.ID == "" {
		return "", fmt.Errorf("%w: invalid create container response", ErrDockerUnavailable)
	}
	return out.ID, nil
}

func (c *HTTPDDockerClient) PutArchive(ctx context.Context, containerID, destPath string, tarStream io.Reader) error {
	path := fmt.Sprintf("/containers/%s/archive?path=%s", url.PathEscape(containerID), url.QueryEscape(destPath))
	_, err := c.doRequest(ctx, http.MethodPut, path, tarStream, "application/x-tar", 64*1024, "put archive")
	return err
}

type cancelOnCloseReadCloser struct {
	io.ReadCloser
	cancel context.CancelFunc
}

func (c *cancelOnCloseReadCloser) Close() error {
	err := c.ReadCloser.Close()
	if c.cancel != nil {
		c.cancel()
	}
	return err
}

func (c *HTTPDDockerClient) AttachContainer(ctx context.Context, containerID string, handshakeTimeout time.Duration) (io.ReadCloser, error) {
	path := fmt.Sprintf("/containers/%s/attach?stdout=1&stderr=1&stream=1", url.PathEscape(containerID))
	streamCtx, cancelStream := context.WithCancel(ctx)
	req, err := http.NewRequestWithContext(streamCtx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		cancelStream()
		return nil, err
	}

	type doResult struct {
		resp *http.Response
		err  error
	}
	ch := make(chan doResult, 1)
	go func() {
		resp, doErr := c.httpClient.Do(req)
		ch <- doResult{resp: resp, err: doErr}
	}()
	discardPendingResponse := func() {
		go func() {
			if pending := <-ch; pending.resp != nil && pending.resp.Body != nil {
				_ = pending.resp.Body.Close()
			}
		}()
	}

	var timerCh <-chan time.Time
	if handshakeTimeout > 0 {
		timer := time.NewTimer(handshakeTimeout)
		timerCh = timer.C
		defer timer.Stop()
	}

	var res doResult
	select {
	case res = <-ch:
	case <-timerCh:
		cancelStream()
		discardPendingResponse()
		return nil, fmt.Errorf("%w: attach handshake timeout after %s", ErrDockerUnavailable, handshakeTimeout)
	case <-ctx.Done():
		cancelStream()
		discardPendingResponse()
		return nil, fmt.Errorf("%w: attach canceled: %v", ErrDockerUnavailable, ctx.Err())
	}

	if res.err != nil {
		if res.resp != nil && res.resp.Body != nil {
			_ = res.resp.Body.Close()
		}
		cancelStream()
		return nil, fmt.Errorf("%w: %v", ErrDockerUnavailable, res.err)
	}
	if res.resp.StatusCode < 200 || res.resp.StatusCode >= 300 {
		body, _ := io.ReadAll(io.LimitReader(res.resp.Body, 16*1024))
		res.resp.Body.Close()
		cancelStream()
		return nil, fmt.Errorf("%w: attach container failed (%d): %s", ErrDockerUnavailable, res.resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return &cancelOnCloseReadCloser{ReadCloser: res.resp.Body, cancel: cancelStream}, nil
}

func (c *HTTPDDockerClient) StartContainer(ctx context.Context, containerID string) error {
	path := fmt.Sprintf("/containers/%s/start", url.PathEscape(containerID))
	_, err := c.doRequest(ctx, http.MethodPost, path, nil, "", 64*1024, "start container")
	return err
}

func (c *HTTPDDockerClient) WaitContainer(ctx context.Context, containerID string) (int64, error) {
	path := fmt.Sprintf("/containers/%s/wait", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		return -1, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return -1, unwrapCtxOrDockerErr(ctx, err, "")
	}
	defer resp.Body.Close()
	body, readErr := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if readErr != nil {
		return -1, unwrapCtxOrDockerErr(ctx, readErr, "read wait response: ")
	}
	if ctxErr := ctx.Err(); ctxErr != nil {
		return -1, ctxErr
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return -1, fmt.Errorf("%w: wait container failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var out struct {
		StatusCode int64 `json:"StatusCode"`
		Error      *struct {
			Message string `json:"Message"`
		} `json:"Error"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		return -1, fmt.Errorf("%w: invalid wait response: %v", ErrDockerUnavailable, err)
	}
	if out.Error != nil && out.Error.Message != "" {
		return out.StatusCode, fmt.Errorf("container wait error: %s", out.Error.Message)
	}
	return out.StatusCode, nil
}

func unwrapCtxOrDockerErr(ctx context.Context, err error, prefix string) error {
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return context.DeadlineExceeded
	}
	if errors.Is(err, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
		return context.Canceled
	}
	return fmt.Errorf("%w: %s%v", ErrDockerUnavailable, prefix, err)
}

func (c *HTTPDDockerClient) InspectContainer(ctx context.Context, containerID string) (ContainerInspect, error) {
	path := fmt.Sprintf("/containers/%s/json", url.PathEscape(containerID))
	return doJSON[ContainerInspect](c, ctx, http.MethodGet, path, nil, 1024*1024, "inspect container")
}

func (c *HTTPDDockerClient) KillContainer(ctx context.Context, containerID string) error {
	path := fmt.Sprintf("/containers/%s/kill?signal=SIGKILL", url.PathEscape(containerID))
	_, err := c.doRequest(ctx, http.MethodPost, path, nil, "", 0, "kill container", http.StatusNotFound, http.StatusConflict)
	return err
}

func (c *HTTPDDockerClient) GetLogs(ctx context.Context, containerID string, maxBytes int) (string, bool, error) {
	path := fmt.Sprintf("/containers/%s/logs?stdout=0&stderr=1", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint(path), nil)
	if err != nil {
		return "", false, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return "", false, fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		return "", false, fmt.Errorf("%w: logs failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return demuxDockerLogs(resp.Body, maxBytes)
}

func (c *HTTPDDockerClient) RemoveContainer(ctx context.Context, containerID string) error {
	path := fmt.Sprintf("/containers/%s?v=1&force=true", url.PathEscape(containerID))
	_, err := c.doRequest(ctx, http.MethodDelete, path, nil, "", 0, "remove container", http.StatusNotFound)
	return err
}

func (c *HTTPDDockerClient) ListSandboxContainers(ctx context.Context) ([]ContainerSummary, error) {
	path := "/containers/json?all=1&filters=" + url.QueryEscape(`{"label":["athena.sandbox.managed=true"]}`)
	return doJSON[[]ContainerSummary](c, ctx, http.MethodGet, path, nil, 4*1024*1024, "list containers")
}

func isDockerMuxHeader(h [8]byte) bool {
	return h[0] <= 2 && h[1] == 0 && h[2] == 0 && h[3] == 0
}

// copyBoundedFrame reads frameLen bytes from r, keeping up to limit-dst.Len() bytes in dst and discarding the rest.
func copyBoundedFrame(dst *bytes.Buffer, r io.Reader, frameLen, limit int64) (truncated bool, eof bool, err error) {
	remaining := limit - int64(dst.Len())
	toCopy := max(int64(0), min(frameLen, remaining))
	truncated = frameLen > remaining

	if toCopy > 0 {
		if _, err := io.CopyN(dst, r, toCopy); err != nil {
			if err == io.EOF || err == io.ErrUnexpectedEOF {
				return truncated, true, nil
			}
			return truncated, false, err
		}
	}
	if discard := frameLen - toCopy; discard > 0 {
		if _, err := io.CopyN(io.Discard, r, discard); err != nil {
			if err == io.EOF || err == io.ErrUnexpectedEOF {
				return truncated, true, nil
			}
			return truncated, false, err
		}
	}
	return truncated, false, nil
}

// demuxDockerLogs parses Docker's 8-byte multiplexed log stream ([type,0,0,0,size_be32]) up to maxBytes.
// Falls back cleanly if the stream does not start with a valid Docker multiplex header.
func demuxDockerLogs(r io.Reader, maxBytes int) (string, bool, error) {
	if maxBytes <= 0 {
		return "", false, nil
	}
	var out bytes.Buffer
	out.Grow(min(maxBytes, 8192))
	truncated := false
	framesRead := 0
	var header [8]byte

	for {
		n, err := io.ReadFull(r, header[:])
		if err == io.EOF && n == 0 {
			break
		}
		if err == io.ErrUnexpectedEOF || (err == io.EOF && n > 0) {
			if framesRead == 0 && n > 0 {
				allowed := min(n, maxBytes-out.Len())
				out.Write(header[:allowed])
				truncated = allowed < n
			}
			break
		}
		if err != nil {
			return out.String(), truncated, err
		}

		if !isDockerMuxHeader(header) {
			if framesRead > 0 {
				return out.String(), truncated, errors.New("corrupt docker multiplexed log header")
			}
			// Fallback to raw plain-text log stream
			allowed := min(8, maxBytes-out.Len())
			out.Write(header[:allowed])
			truncated = allowed < 8
			if remaining := int64(maxBytes - out.Len()); remaining > 0 {
				written, copyErr := io.CopyN(&out, r, remaining)
				if copyErr != nil && copyErr != io.EOF {
					return out.String(), truncated, copyErr
				}
				if written == remaining {
					var probe [1]byte
					if pn, _ := r.Read(probe[:]); pn > 0 {
						truncated = true
					}
				}
			} else {
				var probe [1]byte
				if pn, _ := r.Read(probe[:]); pn > 0 {
					truncated = true
				}
			}
			break
		}

		framesRead++
		frameLen := int64(binary.BigEndian.Uint32(header[4:8]))
		if frameLen == 0 {
			continue
		}
		remaining := int64(maxBytes - out.Len())
		if remaining <= 0 {
			truncated = true
			break
		}
		toCopy := min(frameLen, remaining)
		if _, copyErr := io.CopyN(&out, r, toCopy); copyErr != nil && copyErr != io.EOF {
			if copyErr == io.ErrUnexpectedEOF {
				break
			}
			return out.String(), truncated, copyErr
		}
		if frameLen > remaining {
			truncated = true
			break
		}
	}

	return out.String(), truncated, nil
}

// demuxAttachStream splits Docker's 8-byte multiplexed attach stream into:
// - stream 2 (stderr): user script stdout+stderr logs, bounded by maxLogBytes (response) and maxLogStreamBytes (hard kill budget)
// - stream 1 (stdout): harvested outputs tar archive, bounded by maxStdoutTarBytes
func demuxAttachStream(
	r io.Reader,
	maxLogBytes int,
	maxLogStreamBytes int64,
	maxStdoutTarBytes int64,
	onLogLimitExceeded func(),
) attachResult {
	var logBuf, stdoutBuf bytes.Buffer
	if maxLogBytes > 0 {
		logBuf.Grow(min(maxLogBytes, 8192))
	}
	var res attachResult
	logLimitFired := false
	var header [8]byte

	finish := func(err error) attachResult {
		res.logs = logBuf.String()
		res.stdoutTar = stdoutBuf.Bytes()
		res.err = err
		return res
	}

	for {
		n, err := io.ReadFull(r, header[:])
		if err == io.EOF || err == io.ErrUnexpectedEOF || n < len(header) {
			if err != nil && err != io.EOF && err != io.ErrUnexpectedEOF {
				return finish(err)
			}
			break
		}
		if !isDockerMuxHeader(header) {
			return finish(errors.New("corrupt docker multiplexed attach header"))
		}

		streamType := header[0]
		frameLen := int64(binary.BigEndian.Uint32(header[4:8]))
		if frameLen == 0 {
			continue
		}
		if frameLen > 64*1024*1024 {
			return finish(errors.New("oversized docker attach frame"))
		}

		if streamType == 1 {
			trunc, eof, copyErr := copyBoundedFrame(&stdoutBuf, r, frameLen, maxStdoutTarBytes)
			if trunc {
				res.stdoutOverflow = true
			}
			if copyErr != nil {
				return finish(copyErr)
			}
			if eof {
				return finish(nil)
			}
			continue
		}

		res.totalLogBytes += frameLen
		if maxLogStreamBytes > 0 && res.totalLogBytes > maxLogStreamBytes {
			res.logTruncated = true
			res.logLimitExceeded = true
			if !logLimitFired && onLogLimitExceeded != nil {
				logLimitFired = true
				onLogLimitExceeded()
			}
			_, eof, copyErr := copyBoundedFrame(&logBuf, r, frameLen, 0)
			if copyErr != nil {
				return finish(copyErr)
			}
			if eof {
				return finish(nil)
			}
			continue
		}

		trunc, eof, copyErr := copyBoundedFrame(&logBuf, r, frameLen, int64(maxLogBytes))
		if trunc {
			res.logTruncated = true
		}
		if copyErr != nil {
			return finish(copyErr)
		}
		if eof {
			return finish(nil)
		}
	}

	return finish(nil)
}
