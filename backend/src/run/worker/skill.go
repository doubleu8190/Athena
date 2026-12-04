package worker

import (
	"archive/zip"
	runentity "athena-golang/src/run/entity"
	skillentity "athena-golang/src/skill/entity"
	"bytes"
	"context"
	"encoding/json"
	"errors"

	"fmt"
	"gorm.io/gorm"
	"io"
	"path"
	"slices"
	"strings"
	"unicode/utf8"

	"athena-golang/src/access/service"
	"athena-golang/src/common"
	"athena-golang/src/llm/client"
	"athena-golang/src/skill/runtime"
	"athena-golang/src/skill/service"
)

func skillDefinitions() []llmclient.ToolDefinition {
	return []llmclient.ToolDefinition{
		{Type: "function", Function: llmclient.ToolFunctionSchema{
			Name: "skill_load", Description: "按 slug 加载与当前业务任务匹配的技能指南。",
			Parameters: map[string]any{"type": "object", "required": []string{"slug"},
				"properties": map[string]any{"slug": map[string]string{"type": "string"}}},
		}},
		{Type: "function", Function: llmclient.ToolFunctionSchema{
			Name: "skill_read_resource", Description: "读取技能包内的文本参考资源。",
			Parameters: map[string]any{"type": "object", "required": []string{"slug", "path"},
				"properties": map[string]any{"slug": map[string]string{"type": "string"}, "path": map[string]string{"type": "string"}}},
		}},
	}
}

func skillReference(snapshot skill.Snapshot) string {
	var guide strings.Builder
	for _, item := range snapshot.Skills {
		selected := ""
		if slices.Contains(snapshot.SelectedSkillIDs, item.SkillID) {
			selected = "（本次已选或项目默认）"
		}
		fmt.Fprintf(&guide, "- %s (slug: %s)%s — %s\n",
			strings.Join(strings.Fields(item.Name), " "), item.Slug, selected, strings.Join(strings.Fields(item.Description), " "))
	}
	return common.WrapPromptReference("available_skills", guide.String())
}

func (w *RunWorker) resolveSkill(ctx context.Context, db *gorm.DB, r runentity.Run, args map[string]any) (*skillentity.Skill, *skillentity.SkillVersion, error) {
	var snapshot skill.Snapshot
	if json.Unmarshal(r.SkillSnapshot, &snapshot) != nil || w.access == nil {
		return nil, nil, errors.New("skill_not_found")
	}
	slug, _ := args["slug"].(string)
	id, _ := args["skill_id"].(string)
	index := slices.IndexFunc(snapshot.Skills, func(entry skill.SnapshotEntry) bool {
		return entry.Slug == slug || (id != "" && entry.SkillID == id)
	})
	if index < 0 {
		return nil, nil, errors.New("skill_not_found")
	}
	entry := snapshot.Skills[index]
	var row skillentity.Skill
	if err := db.WithContext(ctx).First(&row, "id = ? AND enabled AND deleted_at IS NULL", entry.SkillID).Error; err != nil {
		return nil, nil, errors.New("skill_not_found")
	}
	allowed, err := access.NewAccessPolicyService(db).CanReadTarget(ctx, r.OwnerID, access.ResourceAccessTarget{
		ResourceType: access.ResourceSkill, ResourceID: row.ID, VisibilityScope: access.VisibilityScope(row.Scope),
		OwnerID: row.OwnerID, OwnerDepartmentID: row.OwnerDepartmentID,
	}, nil)
	if err != nil || !allowed {
		return nil, nil, errors.New("skill_not_found")
	}
	var version skillentity.SkillVersion
	if err := db.WithContext(ctx).First(&version, "id = ? AND skill_id = ?", entry.VersionID, row.ID).Error; err != nil {
		return nil, nil, errors.New("skill_version_not_found")
	}
	return &row, &version, nil
}

func (w *RunWorker) executeSkillRead(ctx context.Context, r runentity.Run, name string, args map[string]any) common.JSONMap {
	row, version, err := w.resolveSkill(ctx, w.db, r, args)
	if err != nil {
		return common.JSONMap{"error": err.Error()}
	}
	if name == "skill_load" {
		return common.JSONMap{
			"status": "ok", "skill_id": row.ID, "slug": row.Slug, "guide": version.Guide,
			"files": version.Manifest["files"], "scripts": version.Manifest["scripts"], "summary": "已加载技能指南: " + row.Slug, "truncated": false,
		}
	}
	resource, _ := args["path"].(string)
	if !strings.HasPrefix(resource, "references/") || path.Clean(resource) != resource ||
		strings.ContainsAny(resource, "\\\x00") || version.ObjectKey == nil || w.store == nil {
		return common.JSONMap{"error": "skill_resource_not_found"}
	}
	body, _, err := w.store.GetObject(ctx, *version.ObjectKey)
	if err != nil {
		return common.JSONMap{"error": "skill_resource_not_found"}
	}
	defer body.Close()
	raw, err := io.ReadAll(io.LimitReader(body, skillrt.MaxSkillZipBytes+1))
	if err != nil || len(raw) > skillrt.MaxSkillZipBytes {
		return common.JSONMap{"error": "skill_resource_unavailable"}
	}
	archive, err := zip.NewReader(bytes.NewReader(raw), int64(len(raw)))
	if err != nil {
		return common.JSONMap{"error": "skill_resource_unavailable"}
	}
	for _, member := range archive.File {
		if member.Name != resource {
			continue
		}
		rc, err := member.Open()
		if err != nil {
			break
		}
		content, readErr := io.ReadAll(io.LimitReader(rc, 256*1024+1))
		rc.Close()
		if readErr != nil || len(content) > 256*1024 || !utf8.Valid(content) || bytes.IndexByte(content, 0) >= 0 {
			return common.JSONMap{"error": "skill_resource_unavailable"}
		}
		return common.JSONMap{
			"status": "ok", "skill_id": row.ID, "path": resource, "content": string(content),
			"summary": "已读取技能资源: " + resource, "truncated": false,
		}
	}
	return common.JSONMap{"error": "skill_resource_not_found"}
}
