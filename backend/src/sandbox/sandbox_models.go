package sandbox

import (
	"strings"
	"time"

	"athena-golang/src/web"
)

const (
	SandboxExecuteToolID    = "builtin_sandbox_execute"
	SandboxExecuteModelName = "sandbox_execute"
	MaxInlineScriptBytes    = 256 * 1024
)

type SandboxInputFile struct {
	Filename string
	Content  []byte
}

type SandboxArtifactFile struct {
	Filename string
	Content  []byte
}

type SandboxExecutionRequest struct {
	ExecutionID            string
	Runtime                string
	PackageZipBytes        []byte
	Entrypoint             string
	InlineScript           string
	Parameters             map[string]any
	InputFiles             []SandboxInputFile
	Timeout                time.Duration
	MaxArtifactBytes       int64
	MaxArtifactsTotalBytes int64
	MaxArtifacts           int
}

type SandboxExecutionResult struct {
	ExitCode  int
	Stdout    string
	Stderr    string
	Truncated bool
	TimedOut  bool
	Artifacts []SandboxArtifactFile
}

type SandboxExecutionClient interface {
	IsRemote() bool
	IsIsolatedRuntimeAvailable() bool
	Execute(req *SandboxExecutionRequest) (*SandboxExecutionResult, error)
}

func NormalizeRuntime(raw string) (string, error) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", "python", "python3":
		return "python", nil
	case "bash", "sh":
		return "bash", nil
	case "node", "nodejs", "javascript":
		return "node", nil
	default:
		return "", web.ErrUnprocessable("sandbox_runtime_invalid")
	}
}

func InlineScriptFilename(rt string) string {
	switch rt {
	case "bash":
		return "script.sh"
	case "node":
		return "script.mjs"
	default:
		return "script.py"
	}
}
