package tool

import (
	mcpentity "athena-golang/src/mcp/entity"
	"encoding/json"
	"fmt"
	"regexp"
	"sort"
	"strings"
)

var templatePlaceholderPattern = regexp.MustCompile(`\{([a-zA-Z0-9_.-]+)\}`)

// FormattedArgument 业务化中文待审批参数条目。
type FormattedArgument struct {
	Key   string `json:"key"`
	Label string `json:"label"`
	Value string `json:"value"`
}

// ApprovalCardProjection 面向业务人员的中文待审批卡片投影。
type ApprovalCardProjection struct {
	DisplayName        string              `json:"display_name"`
	Summary            string              `json:"summary"`
	FormattedArguments []FormattedArgument `json:"formatted_arguments"`
}

func formatArgValue(v any) string {
	if v == nil {
		return ""
	}
	switch val := v.(type) {
	case string:
		return val
	case bool:
		if val {
			return "是"
		}
		return "否"
	case float64:
		if val == float64(int64(val)) {
			return fmt.Sprintf("%d", int64(val))
		}
		return fmt.Sprintf("%v", val)
	default:
		b, err := json.Marshal(val)
		if err != nil {
			return fmt.Sprintf("%v", val)
		}
		return string(b)
	}
}

// RenderApprovalCard 安全渲染审批卡片标题、摘要模板与优先中文标签的参数列表。
func RenderApprovalCard(tool mcpentity.MCPTool, args map[string]any) ApprovalCardProjection {
	title := tool.RemoteName
	if tool.DisplayName != nil && strings.TrimSpace(*tool.DisplayName) != "" {
		title = strings.TrimSpace(*tool.DisplayName)
	}

	paramLabels := make(map[string]string)
	for k, v := range tool.ParameterLabelsJSON {
		if s, ok := v.(string); ok && strings.TrimSpace(s) != "" {
			paramLabels[k] = strings.TrimSpace(s)
		}
	}

	keys := make([]string, 0, len(args))
	for k := range args {
		keys = append(keys, k)
	}
	sort.Strings(keys)

	formatted := make([]FormattedArgument, 0, len(keys))
	for _, k := range keys {
		label := k
		if lbl, ok := paramLabels[k]; ok {
			label = lbl
		}
		formatted = append(formatted, FormattedArgument{
			Key:   k,
			Label: label,
			Value: formatArgValue(args[k]),
		})
	}

	summary := ""
	if tool.ApprovalSummaryTemplate != nil && strings.TrimSpace(*tool.ApprovalSummaryTemplate) != "" {
		tpl := strings.TrimSpace(*tool.ApprovalSummaryTemplate)
		summary = templatePlaceholderPattern.ReplaceAllStringFunc(tpl, func(match string) string {
			sub := templatePlaceholderPattern.FindStringSubmatch(match)
			if len(sub) != 2 {
				return match
			}
			if val, ok := args[sub[1]]; ok {
				return formatArgValue(val)
			}
			return ""
		})
	} else {
		summary = title
	}

	return ApprovalCardProjection{
		DisplayName:        title,
		Summary:            summary,
		FormattedArguments: formatted,
	}
}
