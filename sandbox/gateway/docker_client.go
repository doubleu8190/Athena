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
	"strings"
	"time"
)

var ErrDockerUnavailable = errors.New("docker_unavailable")

// DockerClient defines the minimal Docker Engine HTTP operations needed by the sandbox executor.
type DockerClient interface {
	Ping(ctx context.Context) error
	CreateContainer(ctx context.Context, name string, req ContainerCreateRequest) (string, error)
	PutArchive(ctx context.Context, containerID, destPath string, tarStream io.Reader) error
	AttachContainer(ctx context.Context, containerID string) (io.ReadCloser, error)
	StartContainer(ctx context.Context, containerID string) error
	WaitContainer(ctx context.Context, containerID string) (int64, error)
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
		baseURL:   baseURL,
		apiPrefix: prefix,
		httpClient: &http.Client{
			Transport: transport,
		},
	}, nil
}

func (c *HTTPDDockerClient) endpoint(path string) string {
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	return c.baseURL + c.apiPrefix + path
}

func (c *HTTPDDockerClient) Ping(ctx context.Context) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint("/_ping"), nil)
	if err != nil {
		return err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%w: ping status %d", ErrDockerUnavailable, resp.StatusCode)
	}
	return nil
}

func (c *HTTPDDockerClient) CreateContainer(ctx context.Context, name string, spec ContainerCreateRequest) (string, error) {
	payload, err := json.Marshal(spec)
	if err != nil {
		return "", err
	}
	path := "/containers/create"
	if name != "" {
		path += "?name=" + url.QueryEscape(name)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), bytes.NewReader(payload))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1024*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", fmt.Errorf("%w: create container failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var out struct {
		ID string `json:"Id"`
	}
	if err := json.Unmarshal(body, &out); err != nil || out.ID == "" {
		return "", fmt.Errorf("%w: invalid create container response", ErrDockerUnavailable)
	}
	return out.ID, nil
}

func (c *HTTPDDockerClient) PutArchive(ctx context.Context, containerID, destPath string, tarStream io.Reader) error {
	path := fmt.Sprintf("/containers/%s/archive?path=%s", url.PathEscape(containerID), url.QueryEscape(destPath))
	req, err := http.NewRequestWithContext(ctx, http.MethodPut, c.endpoint(path), tarStream)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/x-tar")
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%w: put archive failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return nil
}

func (c *HTTPDDockerClient) AttachContainer(ctx context.Context, containerID string) (io.ReadCloser, error) {
	path := fmt.Sprintf("/containers/%s/attach?stdout=1&stderr=1&stream=1", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
		resp.Body.Close()
		return nil, fmt.Errorf("%w: attach container failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return resp.Body, nil
}

func (c *HTTPDDockerClient) StartContainer(ctx context.Context, containerID string) error {
	path := fmt.Sprintf("/containers/%s/start", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		return err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%w: start container failed (%d): %s", ErrDockerUnavailable, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return nil
}

func (c *HTTPDDockerClient) WaitContainer(ctx context.Context, containerID string) (int64, error) {
	path := fmt.Sprintf("/containers/%s/wait", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		return -1, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return -1, context.DeadlineExceeded
		}
		if errors.Is(err, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
			return -1, context.Canceled
		}
		return -1, fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	body, readErr := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if readErr != nil {
		if errors.Is(readErr, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return -1, context.DeadlineExceeded
		}
		if errors.Is(readErr, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
			return -1, context.Canceled
		}
		return -1, fmt.Errorf("%w: read wait response: %v", ErrDockerUnavailable, readErr)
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

func (c *HTTPDDockerClient) KillContainer(ctx context.Context, containerID string) error {
	path := fmt.Sprintf("/containers/%s/kill?signal=SIGKILL", url.PathEscape(containerID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint(path), nil)
	if err != nil {
		return err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 16*1024))
	if resp.StatusCode == http.StatusNotFound || resp.StatusCode == http.StatusConflict {
		return nil
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%w: kill container failed (%d)", ErrDockerUnavailable, resp.StatusCode)
	}
	return nil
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
	req, err := http.NewRequestWithContext(ctx, http.MethodDelete, c.endpoint(path), nil)
	if err != nil {
		return err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 16*1024))
	if resp.StatusCode == http.StatusNotFound {
		return nil
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%w: remove container failed (%d)", ErrDockerUnavailable, resp.StatusCode)
	}
	return nil
}

func (c *HTTPDDockerClient) ListSandboxContainers(ctx context.Context) ([]ContainerSummary, error) {
	filtersJSON := `{"label":["athena.sandbox.managed=true"]}`
	path := "/containers/json?all=1&filters=" + url.QueryEscape(filtersJSON)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint(path), nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrDockerUnavailable, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4*1024*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("%w: list containers failed (%d)", ErrDockerUnavailable, resp.StatusCode)
	}
	var list []ContainerSummary
	if err := json.Unmarshal(body, &list); err != nil {
		return nil, fmt.Errorf("%w: invalid container list JSON: %v", ErrDockerUnavailable, err)
	}
	return list, nil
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
				if allowed > 0 {
					out.Write(header[:allowed])
				}
				if allowed < n {
					truncated = true
				}
			}
			break
		}
		if err != nil {
			return out.String(), truncated, err
		}

		isFrameHeader := header[0] <= 2 && header[1] == 0 && header[2] == 0 && header[3] == 0
		if !isFrameHeader {
			if framesRead == 0 {
				// Fallback to raw plain-text log stream
				allowed := min(8, maxBytes-out.Len())
				if allowed > 0 {
					out.Write(header[:allowed])
				}
				if allowed < 8 {
					truncated = true
				}
				if out.Len() < maxBytes {
					remaining := int64(maxBytes - out.Len())
					written, copyErr := io.CopyN(&out, r, remaining)
					if copyErr != nil && copyErr != io.EOF {
						return out.String(), truncated, copyErr
					}
					if written == remaining {
						var probe [1]byte
						pn, _ := r.Read(probe[:])
						if pn > 0 {
							truncated = true
						}
					}
				} else {
					var probe [1]byte
					pn, _ := r.Read(probe[:])
					if pn > 0 {
						truncated = true
					}
				}
				break
			}
			return out.String(), truncated, errors.New("corrupt docker multiplexed log header")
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

		if frameLen <= remaining {
			if _, copyErr := io.CopyN(&out, r, frameLen); copyErr != nil {
				if copyErr == io.EOF || copyErr == io.ErrUnexpectedEOF {
					break
				}
				return out.String(), truncated, copyErr
			}
		} else {
			if _, copyErr := io.CopyN(&out, r, remaining); copyErr != nil && copyErr != io.EOF {
				return out.String(), truncated, copyErr
			}
			truncated = true
			break
		}
	}

	return out.String(), truncated, nil
}

// demuxAttachStream splits Docker's 8-byte multiplexed attach stream into:
// - stream 2 (stderr): user script stdout+stderr logs, bounded by maxLogBytes
// - stream 1 (stdout): harvested outputs tar archive, bounded by maxStdoutTarBytes
func demuxAttachStream(r io.Reader, maxLogBytes int, maxStdoutTarBytes int64) (string, bool, []byte, bool, error) {
	var logBuf bytes.Buffer
	if maxLogBytes > 0 {
		logBuf.Grow(min(maxLogBytes, 8192))
	}
	var stdoutBuf bytes.Buffer
	logTruncated := false
	stdoutOverflow := false
	var header [8]byte

	for {
		n, err := io.ReadFull(r, header[:])
		if err == io.EOF && n == 0 {
			break
		}
		if err == io.ErrUnexpectedEOF || (err == io.EOF && n > 0) {
			break
		}
		if err != nil {
			return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, err
		}

		isFrameHeader := header[0] <= 2 && header[1] == 0 && header[2] == 0 && header[3] == 0
		if !isFrameHeader {
			return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, errors.New("corrupt docker multiplexed attach header")
		}

		streamType := header[0]
		frameLen := int64(binary.BigEndian.Uint32(header[4:8]))
		if frameLen == 0 {
			continue
		}
		if frameLen > 64*1024*1024 {
			return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, errors.New("oversized docker attach frame")
		}

		switch streamType {
		case 1:
			remaining := maxStdoutTarBytes - int64(stdoutBuf.Len())
			if remaining <= 0 {
				stdoutOverflow = true
				if _, copyErr := io.CopyN(io.Discard, r, frameLen); copyErr != nil {
					if copyErr == io.EOF || copyErr == io.ErrUnexpectedEOF {
						return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, nil
					}
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
				continue
			}
			if frameLen <= remaining {
				if _, copyErr := io.CopyN(&stdoutBuf, r, frameLen); copyErr != nil {
					if copyErr == io.EOF || copyErr == io.ErrUnexpectedEOF {
						return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, nil
					}
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
			} else {
				if _, copyErr := io.CopyN(&stdoutBuf, r, remaining); copyErr != nil && copyErr != io.EOF {
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
				stdoutOverflow = true
				if _, copyErr := io.CopyN(io.Discard, r, frameLen-remaining); copyErr != nil && copyErr != io.EOF && copyErr != io.ErrUnexpectedEOF {
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
			}
		default:
			remaining := int64(maxLogBytes - logBuf.Len())
			if remaining <= 0 {
				logTruncated = true
				if _, copyErr := io.CopyN(io.Discard, r, frameLen); copyErr != nil {
					if copyErr == io.EOF || copyErr == io.ErrUnexpectedEOF {
						return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, nil
					}
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
				continue
			}
			if frameLen <= remaining {
				if _, copyErr := io.CopyN(&logBuf, r, frameLen); copyErr != nil {
					if copyErr == io.EOF || copyErr == io.ErrUnexpectedEOF {
						return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, nil
					}
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
			} else {
				if _, copyErr := io.CopyN(&logBuf, r, remaining); copyErr != nil && copyErr != io.EOF {
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
				logTruncated = true
				if _, copyErr := io.CopyN(io.Discard, r, frameLen-remaining); copyErr != nil && copyErr != io.EOF && copyErr != io.ErrUnexpectedEOF {
					return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, copyErr
				}
			}
		}
	}

	return logBuf.String(), logTruncated, stdoutBuf.Bytes(), stdoutOverflow, nil
}
