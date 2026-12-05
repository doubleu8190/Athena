package sandbox

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"athena-golang/src/config"
)

type sandboxRTFunc func(*http.Request) (*http.Response, error)

func (f sandboxRTFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func buildTestZip(t *testing.T, files map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range files {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatalf("zip create: %v", err)
		}
		_, _ = w.Write([]byte(content))
	}
	_ = zw.Close()
	return buf.Bytes()
}

func TestSandboxModels(t *testing.T) {
	for _, tc := range []struct {
		in   string
		want string
		ok   bool
	}{
		{"", "python", true},
		{"python3", "python", true},
		{"sh", "bash", true},
		{"javascript", "node", true},
		{"ruby", "", false},
	} {
		got, err := NormalizeRuntime(tc.in)
		if (err == nil) != tc.ok || got != tc.want {
			t.Fatalf("NormalizeRuntime(%q) = %q, %v", tc.in, got, err)
		}
	}
	if InlineScriptFilename("bash") != "script.sh" || InlineScriptFilename("node") != "script.mjs" || InlineScriptFilename("python") != "script.py" {
		t.Fatalf("InlineScriptFilename mismatch")
	}
}

func TestLocalProcessSandboxClient(t *testing.T) {
	props := &config.AthenaProperties{
		Sandbox: config.SandboxProperties{Mode: "local", TimeoutSeconds: 5},
	}
	deleg := NewDelegatingSandboxExecutionClient(props)
	if deleg.IsRemote() || deleg.IsIsolatedRuntimeAvailable() {
		t.Fatalf("expected local delegating client")
	}
	if (&DelegatingSandboxExecutionClient{}).IsRemote() {
		t.Fatalf("nil props should not be remote")
	}
	local := NewLocalProcessSandboxClient(props)
	if local.IsRemote() || local.IsIsolatedRuntimeAvailable() {
		t.Fatalf("local client flags unexpected")
	}

	// Validation errors
	if _, err := local.Execute(nil); err == nil {
		t.Fatalf("expected error on nil req")
	}
	if _, err := local.Execute(&SandboxExecutionRequest{Runtime: "ruby", InlineScript: "x"}); err == nil {
		t.Fatalf("expected error on invalid runtime")
	}
	if _, err := local.Execute(&SandboxExecutionRequest{Runtime: "bash"}); err == nil {
		t.Fatalf("expected error when neither inline nor zip")
	}

	// Bash inline script with input file, parameters, and output artifact
	res, err := deleg.Execute(&SandboxExecutionRequest{
		ExecutionID:  "ex1",
		Runtime:      "bash",
		InlineScript: `cat "$ATHENA_INPUTS_DIR/in.txt"; echo "art-data" > "$ATHENA_OUTPUTS_DIR/out.txt"`,
		Parameters:   map[string]any{"k": "v"},
		InputFiles: []SandboxInputFile{
			{Filename: "in.txt", Content: []byte("hello-in")},
			{Filename: ".", Content: []byte("ignored")},
		},
		MaxArtifacts:           2,
		MaxArtifactsTotalBytes: 1024,
	})
	if err != nil {
		t.Fatalf("bash execute failed: %v", err)
	}
	if res.ExitCode != 0 || !strings.Contains(res.Stdout, "hello-in") || len(res.Artifacts) != 1 || res.Artifacts[0].Filename != "out.txt" {
		t.Fatalf("unexpected bash result: %+v", res)
	}

	// Non-zero exit code
	resFail, err := local.Execute(&SandboxExecutionRequest{
		Runtime:      "bash",
		InlineScript: "echo err >&2; exit 3",
	})
	if err != nil || resFail.ExitCode != 3 || !strings.Contains(resFail.Stderr, "err") {
		t.Fatalf("unexpected non-zero exit result: %+v %v", resFail, err)
	}

	// Zip package execution
	zipBytes := buildTestZip(t, map[string]string{
		"scripts/run.sh": "echo from-zip",
	})
	resZip, err := local.Execute(&SandboxExecutionRequest{
		Runtime:         "bash",
		PackageZipBytes: zipBytes,
		Entrypoint:      "scripts/run.sh",
	})
	if err != nil || resZip.ExitCode != 0 || !strings.Contains(resZip.Stdout, "from-zip") {
		t.Fatalf("zip execute failed: %+v %v", resZip, err)
	}

	// Invalid zip & invalid entrypoint
	if _, err := local.Execute(&SandboxExecutionRequest{Runtime: "bash", PackageZipBytes: []byte("not-zip"), Entrypoint: "a.sh"}); err == nil {
		t.Fatalf("expected error on invalid zip")
	}
	if _, err := local.Execute(&SandboxExecutionRequest{Runtime: "bash", PackageZipBytes: zipBytes, Entrypoint: "../bad.sh"}); err == nil {
		t.Fatalf("expected error on bad entrypoint")
	}

	// limitedBuffer truncation
	var b bytes.Buffer
	lb := &limitedBuffer{buf: &b, max: 4}
	_, _ = lb.Write([]byte("abcdef"))
	if b.String() != "abcd" {
		t.Fatalf("limitedBuffer = %q", b.String())
	}
}

func TestRemoteHTTPSandboxClient(t *testing.T) {
	props := &config.AthenaProperties{
		Sandbox: config.SandboxProperties{Mode: "remote", Endpoint: "https://sandbox.local", AuthToken: "tok"},
	}
	deleg := NewDelegatingSandboxExecutionClient(props)
	if !deleg.IsRemote() || !deleg.IsIsolatedRuntimeAvailable() {
		t.Fatalf("expected remote delegating client available")
	}

	// Unavailable remote
	unavail := NewRemoteHTTPSandboxClient(&config.AthenaProperties{})
	if unavail.IsIsolatedRuntimeAvailable() {
		t.Fatalf("expected unavailable")
	}
	if _, err := unavail.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "print(1)"}); err == nil {
		t.Fatalf("expected error when unavailable")
	}

	remote := NewRemoteHTTPSandboxClient(props)
	artB64 := base64.StdEncoding.EncodeToString([]byte("result-bytes"))
	remote.httpClient.Transport = sandboxRTFunc(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("X-Sandbox-Token") != "tok" {
			t.Errorf("missing auth token header")
		}
		body := `{"exit_code":0,"output":"ok-out","stderr":"","truncated":false,"timed_out":false,"artifacts":[{"filename":"a.txt","content_base64":"` + artB64 + `"},{"filename":"bad.txt","content_base64":"!!!"}]}`
		return &http.Response{
			StatusCode: http.StatusOK,
			Body:       io.NopCloser(strings.NewReader(body)),
			Header:     make(http.Header),
		}, nil
	})
	res, err := remote.Execute(&SandboxExecutionRequest{
		ExecutionID:     "e1",
		Runtime:         "python",
		InlineScript:    "print(1)",
		Parameters:      map[string]any{"x": 1},
		PackageZipBytes: []byte("zip"),
		InputFiles:      []SandboxInputFile{{Filename: "in.txt", Content: []byte("hi")}},
	})
	if err != nil || res.Stdout != "ok-out" || len(res.Artifacts) != 1 {
		t.Fatalf("remote Execute failed: %+v %v", res, err)
	}

	// Non-2xx status
	remote.httpClient.Transport = sandboxRTFunc(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: http.StatusBadGateway, Body: io.NopCloser(strings.NewReader("err")), Header: make(http.Header)}, nil
	})
	if _, err := remote.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "1"}); err == nil {
		t.Fatalf("expected error on 502")
	}

	// Invalid JSON
	remote.httpClient.Transport = sandboxRTFunc(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader("{bad")), Header: make(http.Header)}, nil
	})
	if _, err := remote.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "1"}); err == nil {
		t.Fatalf("expected error on bad json")
	}

	// Network error
	remote.httpClient.Transport = sandboxRTFunc(func(r *http.Request) (*http.Response, error) {
		return nil, errors.New("dial err")
	})
	if _, err := remote.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "1"}); err == nil {
		t.Fatalf("expected error on transport failure")
	}
}

type fakeSandboxClient struct {
	available bool
	res       *SandboxExecutionResult
	err       error
}

func (f fakeSandboxClient) IsRemote() bool                   { return true }
func (f fakeSandboxClient) IsIsolatedRuntimeAvailable() bool { return f.available }
func (f fakeSandboxClient) Execute(req *SandboxExecutionRequest) (*SandboxExecutionResult, error) {
	return f.res, f.err
}

func TestSandboxToolExecutorAndWorkspace(t *testing.T) {
	ws := NewSandboxWorkspaceService(nil, nil)
	if in, err := ws.CollectInputFiles(context.Background(), "s1", "u1", nil); err != nil || in != nil {
		t.Fatalf("CollectInputFiles empty unexpected")
	}
	if arts, err := ws.PersistArtifacts(context.Background(), "s1", "u1", "c1", nil); err != nil || arts != nil {
		t.Fatalf("PersistArtifacts empty unexpected")
	}

	props := &config.AthenaProperties{
		Sandbox: config.SandboxProperties{ToolEnabled: true, TimeoutSeconds: 10, MaxTimeoutSeconds: 30},
	}
	execDisabled := NewSandboxToolExecutor(fakeSandboxClient{available: false}, ws, props)
	if execDisabled.IsToolEnabled() {
		t.Fatalf("expected disabled")
	}
	if _, err := execDisabled.ExecuteInlineScript(context.Background(), "s1", "u1", "c1", "python", "print(1)", nil, 5); err == nil {
		t.Fatalf("expected disabled error")
	}

	execOK := NewSandboxToolExecutor(fakeSandboxClient{
		available: true,
		res:       &SandboxExecutionResult{ExitCode: 0, Stdout: "hi", Stderr: "", TimedOut: false},
	}, ws, props)
	if !execOK.IsToolEnabled() {
		t.Fatalf("expected enabled")
	}
	if _, err := execOK.ExecuteInlineScript(context.Background(), "s1", "u1", "c1", "python", "", nil, 5); err == nil {
		t.Fatalf("expected empty script error")
	}
	if _, err := execOK.ExecuteInlineScript(context.Background(), "s1", "u1", "c1", "ruby", "x", nil, 5); err == nil {
		t.Fatalf("expected bad runtime error")
	}
	out, err := execOK.ExecuteInlineScript(context.Background(), "s1", "u1", "c1", "python", "print(1)", nil, 5)
	if err != nil || out["stdout"] != "hi" {
		t.Fatalf("ExecuteInlineScript failed: %+v %v", out, err)
	}

	// ExecuteSkillPackage
	stdout, stderr, code, _, err := execOK.ExecuteSkillPackage(context.Background(), "ex1", "python", []byte("zip"), "main.py", nil, "s1", "u1", "tc1", nil)
	if err != nil || stdout != "hi" || stderr != "" || code != 0 {
		t.Fatalf("ExecuteSkillPackage failed: %q %q %d %v", stdout, stderr, code, err)
	}
	execNil := NewSandboxToolExecutor(nil, ws, props)
	if _, _, _, _, err := execNil.ExecuteSkillPackage(context.Background(), "ex1", "python", nil, "main.py", nil, "s1", "u1", "tc1", nil); err == nil {
		t.Fatalf("expected error for nil client")
	}
	_ = time.Second
}
