package skillrt

import (
	"archive/zip"
	"bytes"
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"athena-golang/src/common"
)

const MaxScriptLogBytes = 256 * 1024

// ScriptExecutor 受限临时目录 Python Skill 脚本执行器。
type ScriptExecutor struct {
	pythonExecutable string
	tempRoot         string
}

// NewScriptExecutor 创建脚本执行器。
func NewScriptExecutor(pythonExecutable, tempRoot string) *ScriptExecutor {
	if pythonExecutable == "" {
		pythonExecutable = "python3"
	}
	if tempRoot == "" {
		tempRoot = filepath.Join(os.TempDir(), "athena-skill-executions")
	}
	return &ScriptExecutor{
		pythonExecutable: pythonExecutable,
		tempRoot:         tempRoot,
	}
}

// ExecutionOutput 脚本执行输出。
type ExecutionOutput struct {
	ExitCode  int
	Log       string
	Truncated bool
	TimedOut  bool
}

// Execute 将 Zip 技能包解压到隔离临时目录后执行指定相对路径脚本，并在结束后清理目录。
func (e *ScriptExecutor) Execute(ctx context.Context, zipBytes []byte, scriptRelPath string, env map[string]string, timeout time.Duration) (*ExecutionOutput, error) {
	if strings.Contains(scriptRelPath, "..") || filepath.IsAbs(scriptRelPath) {
		return nil, common.NewMemberPathError("skill_script_path_invalid", scriptRelPath)
	}
	if err := os.MkdirAll(e.tempRoot, 0o750); err != nil {
		return nil, err
	}
	workDir, err := os.MkdirTemp(e.tempRoot, "exec_*")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(workDir)

	if err := extractZipSafe(zipBytes, workDir); err != nil {
		return nil, err
	}
	target := filepath.Join(workDir, filepath.Clean(scriptRelPath))
	if !strings.HasPrefix(target, workDir+string(filepath.Separator)) {
		return nil, common.NewMemberPathError("skill_script_path_invalid", scriptRelPath)
	}

	if timeout <= 0 {
		timeout = 60 * time.Second
	}
	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	cmd := exec.CommandContext(runCtx, e.pythonExecutable, target)
	cmd.Dir = workDir
	cmdEnv := []string{"PATH=" + os.Getenv("PATH"), "PYTHONUNBUFFERED=1"}
	for k, v := range env {
		cmdEnv = append(cmdEnv, fmt.Sprintf("%s=%s", k, v))
	}
	cmd.Env = cmdEnv

	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf

	err = cmd.Run()
	rawLog := buf.Bytes()
	truncated := false
	if len(rawLog) > MaxScriptLogBytes {
		rawLog = rawLog[:MaxScriptLogBytes]
		truncated = true
	}
	exitCode := 0
	if err != nil {
		var ee *exec.ExitError
		if ok := strings.Contains(err.Error(), "exit status"); ok {
			_ = ee
		}
		if cmd.ProcessState != nil {
			exitCode = cmd.ProcessState.ExitCode()
		} else {
			exitCode = -1
		}
	}
	return &ExecutionOutput{
		ExitCode:  exitCode,
		Log:       string(rawLog),
		Truncated: truncated,
		TimedOut:  runCtx.Err() == context.DeadlineExceeded,
	}, nil
}

func extractZipSafe(data []byte, destDir string) error {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return err
	}
	for _, f := range zr.File {
		clean := filepath.Clean(f.Name)
		if filepath.IsAbs(clean) || strings.HasPrefix(clean, "..") {
			continue
		}
		target := filepath.Join(destDir, clean)
		if !strings.HasPrefix(target, destDir+string(filepath.Separator)) && target != destDir {
			continue
		}
		if f.FileInfo().IsDir() {
			_ = os.MkdirAll(target, 0o750)
			continue
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o750); err != nil {
			return err
		}
		rc, err := f.Open()
		if err != nil {
			return err
		}
		out, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o640)
		if err != nil {
			_ = rc.Close()
			return err
		}
		_, copyErr := io.Copy(out, io.LimitReader(rc, MaxSkillUncompressed))
		_ = out.Close()
		_ = rc.Close()
		if copyErr != nil {
			return copyErr
		}
	}
	return nil
}
