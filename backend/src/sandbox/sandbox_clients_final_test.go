package sandbox

import (
	"archive/zip"
	"bytes"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"athena-golang/src/config"
)

type sbFinalRT func(*http.Request) (*http.Response, error)

func (f sbFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestSandboxClientsFinalBranches(t *testing.T) {
	// 1. DelegatingSandboxExecutionClient (remote mode unavailable -> error; local mode -> executes)
	remProps := &config.AthenaProperties{Sandbox: config.SandboxProperties{Mode: "remote"}}
	del := NewDelegatingSandboxExecutionClient(remProps)
	if !del.IsRemote() || del.IsIsolatedRuntimeAvailable() {
		t.Fatal("unexpected delegating remote flags")
	}
	if _, err := del.Execute(&SandboxExecutionRequest{Runtime: "bash", InlineScript: "echo hi"}); err == nil {
		t.Fatal("expected sandbox_unavailable for unconfigured remote")
	}

	locDel := NewDelegatingSandboxExecutionClient(&config.AthenaProperties{Sandbox: config.SandboxProperties{Mode: "local"}})
	if res, err := locDel.Execute(&SandboxExecutionRequest{Runtime: "bash", InlineScript: "echo ok", Timeout: 5 * time.Second}); err != nil || !strings.Contains(res.Stdout, "ok") {
		t.Fatalf("local delegating execute failed: %+v %v", res, err)
	}

	// 2. LocalProcessSandboxClient validation & exit error & artifact limit
	lc := NewLocalProcessSandboxClient(&config.AthenaProperties{Sandbox: config.SandboxProperties{TimeoutSeconds: 5}})
	if _, err := lc.Execute(nil); err == nil {
		t.Fatal("expected error on nil req")
	}
	if _, err := lc.Execute(&SandboxExecutionRequest{Runtime: "ruby", InlineScript: "puts 1"}); err == nil {
		t.Fatal("expected unsupported runtime")
	}
	if _, err := lc.Execute(&SandboxExecutionRequest{Runtime: "bash"}); err == nil {
		t.Fatal("expected invalid when neither pkg nor inline")
	}
	if res, err := lc.Execute(&SandboxExecutionRequest{
		Runtime:                "bash",
		InlineScript:           `echo "a" > "$ATHENA_OUTPUTS_DIR/1.txt"; echo "bbbbbb" > "$ATHENA_OUTPUTS_DIR/2.txt"; exit 2`,
		InputFiles:             []SandboxInputFile{{Filename: "..", Content: []byte("skip")}, {Filename: "in.txt", Content: []byte("ok")}},
		MaxArtifacts:           2,
		MaxArtifactsTotalBytes: 4,
		Timeout:                5 * time.Second,
	}); err != nil || res.ExitCode != 2 || len(res.Artifacts) != 1 {
		t.Fatalf("expected exit 2 and 1 artifact under total limit, got %+v %v", res, err)
	}

	// 3. LocalProcessSandboxClient with PackageZipBytes (bash) & python runtime
	var pkgBuf bytes.Buffer
	pzw := zip.NewWriter(&pkgBuf)
	pfw, _ := pzw.Create("scripts/run.sh")
	_, _ = pfw.Write([]byte("echo from_pkg\n"))
	_ = pzw.Close()
	if res, err := lc.Execute(&SandboxExecutionRequest{
		Runtime:         "bash",
		Entrypoint:      "scripts/run.sh",
		PackageZipBytes: pkgBuf.Bytes(),
		Timeout:         5 * time.Second,
	}); err != nil || !strings.Contains(res.Stdout, "from_pkg") {
		t.Fatalf("pkg execute failed: %+v %v", res, err)
	}
	lcPy := NewLocalProcessSandboxClient(&config.AthenaProperties{
		Skill: config.SkillProperties{PythonExecutable: "python3"},
	})
	if res, err := lcPy.Execute(&SandboxExecutionRequest{
		Runtime:      "python",
		InlineScript: "print('py_ok')",
		Timeout:      5 * time.Second,
	}); err != nil || !strings.Contains(res.Stdout, "py_ok") {
		t.Fatalf("python execute failed: %+v %v", res, err)
	}

	// 4. extractZipToDir edge cases (invalid zip, directory entry, traversal)
	if err := extractZipToDir([]byte("not-a-zip"), t.TempDir()); err == nil {
		t.Fatal("expected skill_package_invalid")
	}
	var zBuf bytes.Buffer
	zw := zip.NewWriter(&zBuf)
	_, _ = zw.Create("sub/")
	fw, _ := zw.Create("../evil.py")
	_, _ = fw.Write([]byte("x"))
	_ = zw.Close()
	if err := extractZipToDir(zBuf.Bytes(), t.TempDir()); err == nil {
		t.Fatal("expected traversal error")
	}

	// 4. RemoteHTTPSandboxClient error & output-fallback branches
	rc := NewRemoteHTTPSandboxClient(&config.AthenaProperties{
		Sandbox: config.SandboxProperties{Endpoint: "https://sbx.local", AuthToken: "tok"},
	})
	rc.httpClient = &http.Client{Transport: sbFinalRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 500, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("fail"))}, nil
	})}
	if _, err := rc.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "print(1)", PackageZipBytes: []byte("pk")}); err == nil {
		t.Fatal("expected sandbox_execution_failed on 500")
	}
	rc.httpClient = &http.Client{Transport: sbFinalRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("not-json"))}, nil
	})}
	if _, err := rc.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "print(1)"}); err == nil {
		t.Fatal("expected sandbox_response_invalid")
	}
	rc.httpClient = &http.Client{Transport: sbFinalRT(func(*http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"exit_code":0,"output":"fallback_out","artifacts":[{"filename":"bad.bin","content_base64":"!!!"}]}`)),
		}, nil
	})}
	res, err := rc.Execute(&SandboxExecutionRequest{Runtime: "python", InlineScript: "print(1)", Parameters: map[string]any{"k": "v"}})
	if err != nil || res.Stdout != "fallback_out" || len(res.Artifacts) != 0 {
		t.Fatalf("expected fallback_out and 0 valid artifacts, got %+v %v", res, err)
	}
}
