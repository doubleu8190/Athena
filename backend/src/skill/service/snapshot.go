package skill

import (
	"context"
	"net/http"
	"slices"
	"strings"

	"athena-golang/src/common"
)

type SnapshotEntry struct {
	SkillID          string `json:"skill_id"`
	Slug             string `json:"slug"`
	Name             string `json:"name"`
	Description      string `json:"description"`
	Scope            string `json:"scope"`
	VersionID        string `json:"version_id"`
	VersionLabel     string `json:"version_label"`
	RequiresApproval bool   `json:"requires_approval"`
}

type Snapshot struct {
	Version          int             `json:"version"`
	SelectedSkillIDs []string        `json:"selected_skill_ids"`
	Skills           []SnapshotEntry `json:"skills"`
}

func (s *SkillService) BuildSnapshot(ctx context.Context, ownerID string, requested, defaults []string) (*Snapshot, error) {
	directory, err := s.ListUserDirectory(ctx, ownerID)
	if err != nil {
		return nil, err
	}
	snap := &Snapshot{Version: 1, SelectedSkillIDs: []string{}, Skills: []SnapshotEntry{}}
	visible := make(map[string]bool, len(directory))
	for _, skill := range directory {
		if skill.CurrentVersionID == nil || skill.CurrentVersionLabel == nil {
			continue
		}
		visible[skill.ID] = true
		snap.Skills = append(snap.Skills, SnapshotEntry{
			SkillID: skill.ID, Slug: skill.Slug, Name: skill.Name, Description: skill.Description, Scope: skill.Scope,
			VersionID: *skill.CurrentVersionID, VersionLabel: *skill.CurrentVersionLabel,
			RequiresApproval: skill.ScriptRequiresApproval,
		})
	}
	selected := requested
	if len(selected) == 0 {
		selected = defaults
	}
	for _, raw := range selected {
		id := strings.TrimSpace(raw)
		if !visible[id] {
			if len(requested) > 0 {
				return nil, common.NewDomainError(http.StatusUnprocessableEntity, "run_skill_ids_invalid")
			}
			continue
		}
		if !slices.Contains(snap.SelectedSkillIDs, id) {
			snap.SelectedSkillIDs = append(snap.SelectedSkillIDs, id)
		}
	}
	return snap, nil
}
