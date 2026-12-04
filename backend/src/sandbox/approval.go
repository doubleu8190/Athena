package sandbox

import (
	runentity "athena-golang/src/run/entity"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"unicode/utf16"
)

const ToolName = "sandbox_execute"
const ToolID = "builtin_sandbox_execute"

type Approval struct {
	CanApprove bool     `json:"can_approve"`
	Runtime    string   `json:"runtime"`
	Purpose    string   `json:"purpose"`
	Script     string   `json:"script"`
	SHA256     string   `json:"script_sha256"`
	LineCount  int      `json:"line_count"`
	CharCount  int      `json:"char_count"`
	InputIDs   []string `json:"input_file_ids"`
	Timeout    *int     `json:"timeout_seconds"`
}

func ProjectApproval(args map[string]any, run runentity.Run) Approval {
	runtime := "python"
	if value, ok := args["runtime"].(string); ok {
		runtime = strings.ToLower(strings.TrimSpace(value))
		if runtime == "" {
			runtime = "auto"
		}
	}
	script, _ := args["script"].(string)
	purpose, _ := args["purpose"].(string)
	charCount := len(utf16.Encode([]rune(script)))
	approval := Approval{
		Runtime: runtime, Script: script, Purpose: purpose,
		CharCount: charCount, InputIDs: []string{},
	}
	if script != "" {
		approval.LineCount = strings.Count(script, "\n") + 1
	}
	switch runtime {
	case "python", "bash", "sh", "node", "auto":
		approval.CanApprove = strings.TrimSpace(script) != "" && charCount <= 64000 && !strings.ContainsRune(script, 0)
	}
	var explicit []string
	if values, ok := args["input_file_ids"].([]any); ok {
		for _, value := range values {
			if id, ok := value.(string); ok {
				explicit = append(explicit, id)
			}
		}
	}
	var runFiles []string
	_ = json.Unmarshal(run.InputFileIDs, &runFiles)
	seen := map[string]bool{}
	for _, id := range append(explicit, runFiles...) {
		id = strings.TrimSpace(id)
		if id != "" && !seen[id] {
			seen[id] = true
			approval.InputIDs = append(approval.InputIDs, id)
		}
	}
	timeout := ""
	if seconds, ok := args["timeout_seconds"].(float64); ok {
		value := int(min(2147483647, max(1, seconds)))
		approval.Timeout = &value
		timeout = strconv.Itoa(value)
	}
	var canonical strings.Builder
	fmt.Fprintf(&canonical, "sandbox_approval_v1\n%d:%s\n%d:%s\n%d\n", len(runtime), runtime, len(timeout), timeout, len(approval.InputIDs))
	for _, id := range approval.InputIDs {
		fmt.Fprintf(&canonical, "%d:%s\n", len(utf16.Encode([]rune(id))), id)
	}
	fmt.Fprintf(&canonical, "%d:%s", charCount, script)
	digest := sha256.Sum256([]byte(canonical.String()))
	approval.SHA256 = hex.EncodeToString(digest[:])
	return approval
}
