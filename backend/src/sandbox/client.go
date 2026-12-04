package sandbox

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"athena-golang/src/common"
)

type InputFile struct {
	Filename string `json:"filename"`
	Content  []byte `json:"content_base64"`
}

type Artifact struct {
	Filename string `json:"filename"`
	Content  []byte `json:"content_base64"`
	Size     int64  `json:"size_bytes"`
}

type Result struct {
	ExecutionID        string     `json:"execution_id"`
	ExitCode           *int       `json:"exit_code"`
	TimedOut           bool       `json:"timed_out"`
	Output             string     `json:"output"`
	Truncated          bool       `json:"truncated"`
	Artifacts          []Artifact `json:"artifacts"`
	ArtifactsTruncated bool       `json:"artifacts_truncated"`
}

type Client struct {
	endpoint   string
	token      string
	http       *http.Client
	timeout    int
	maxTimeout int
}

func NewClient(endpoint, token string, timeout, maxTimeout int) (*Client, error) {
	endpoint = strings.TrimRight(strings.TrimSpace(endpoint), "/")
	token = strings.TrimSpace(token)
	u, err := url.Parse(endpoint)
	if err != nil || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" ||
		(u.Scheme != "http" && u.Scheme != "https") || token == "" {
		return nil, errors.New("sandbox endpoint and auth token are required")
	}
	return &Client{
		endpoint: endpoint, token: token, timeout: timeout, maxTimeout: maxTimeout,
		http: &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
	}, nil
}

func (c *Client) Execute(ctx context.Context, approval Approval, inputs []InputFile) (*Result, error) {
	timeout := c.timeout
	if approval.Timeout != nil {
		timeout = *approval.Timeout
	}
	timeout = min(c.maxTimeout, timeout)
	return c.execute(ctx, timeout, map[string]any{
		"runtime": approval.Runtime, "inline_script": approval.Script,
		"parameters_json": "{}", "input_files": inputs,
	})
}

func (c *Client) ExecutePackage(ctx context.Context, entrypoint string, archive, parameters []byte, inputs []InputFile) (*Result, error) {
	return c.execute(ctx, min(c.timeout, c.maxTimeout), map[string]any{
		"runtime": "auto", "entrypoint": entrypoint, "package_zip_base64": archive,
		"parameters_json": string(parameters), "input_files": inputs,
	})
}

func (c *Client) execute(ctx context.Context, timeout int, payload map[string]any) (*Result, error) {
	id := common.NewID("sbxexec")
	payload["execution_id"] = id
	payload["timeout_seconds"] = timeout
	body, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, time.Duration(timeout+15)*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint+"/v1/execute", bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Sandbox-Token", c.token)
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, errors.New("sandbox_gateway_unavailable")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("sandbox_gateway_rejected")
	}
	const limit = 80 << 20
	raw, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || len(raw) > limit {
		return nil, errors.New("sandbox_response_invalid")
	}
	var result Result
	if err := json.Unmarshal(raw, &result); err != nil || result.ExecutionID != id || result.ExitCode == nil {
		return nil, errors.New("sandbox_response_invalid")
	}
	return &result, nil
}
