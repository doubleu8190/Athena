package skillrt

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path"
	"regexp"
	"strings"
	"unicode/utf8"

	"gopkg.in/yaml.v3"

	"athena-golang/src/common"
)

const (
	MaxPersonalMarkdownBytes = 256 * 1024
	MaxSkillZipBytes         = 25 * 1024 * 1024
	MaxSkillUncompressed     = 50 * 1024 * 1024
	MaxSkillZipEntries       = 200
)

var slugPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)

// ParsedMarkdownSkill Markdown 格式 Skill 的解析结果。
type ParsedMarkdownSkill struct {
	Slug          string         `json:"slug"`
	Name          string         `json:"name"`
	Description   string         `json:"description"`
	StarterPrompt *string        `json:"starter_prompt"`
	Guide         string         `json:"guide"`
	Manifest      map[string]any `json:"manifest"`
}

// InspectedSkillZip Zip 技能包的校验结果。
type InspectedSkillZip struct {
	Slug         string         `json:"slug"`
	Guide        string         `json:"guide"`
	Manifest     map[string]any `json:"manifest"`
	SHA256       string         `json:"sha256"`
	Requirements []string       `json:"requirements"`
}

// ParseMarkdownSkill 解析含 YAML Frontmatter 的 Markdown Skill，并带安全 field 定位报错。
func ParseMarkdownSkill(raw string) (*ParsedMarkdownSkill, error) {
	if len(raw) > MaxPersonalMarkdownBytes {
		return nil, common.NewFieldError("skill_markdown_too_large", "markdown")
	}
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil, common.NewFieldError("skill_markdown_empty", "markdown")
	}

	var fmRaw, guide string
	if strings.HasPrefix(trimmed, "---") {
		rest := strings.TrimPrefix(trimmed, "---")
		rest = strings.TrimLeft(rest, " \t")
		if strings.HasPrefix(rest, "\r\n") {
			rest = strings.TrimPrefix(rest, "\r\n")
		} else if strings.HasPrefix(rest, "\n") {
			rest = strings.TrimPrefix(rest, "\n")
		} else {
			return nil, common.NewFieldError("skill_frontmatter_invalid", "markdown")
		}
		idx := strings.Index(rest, "\n---")
		if idx < 0 {
			return nil, common.NewFieldError("skill_frontmatter_invalid", "markdown")
		}
		fmRaw = rest[:idx]
		after := rest[idx+4:]
		after = strings.TrimPrefix(after, "\r")
		guide = strings.TrimSpace(after)
	} else {
		guide = trimmed
	}

	meta := map[string]any{}
	if strings.TrimSpace(fmRaw) != "" {
		if err := yaml.Unmarshal([]byte(fmRaw), &meta); err != nil {
			return nil, common.NewFieldError("skill_frontmatter_invalid", "markdown")
		}
	}

	strField := func(k string) string {
		if v, ok := meta[k]; ok && v != nil {
			if s, ok := v.(string); ok {
				return strings.TrimSpace(s)
			}
		}
		return ""
	}
	slug := strField("slug")
	name := strField("name")
	desc := strField("description")
	explicitSlug := slug
	if name == "" {
		name = slug
	}
	if slug == "" && name != "" {
		candidate := strings.ToLower(strings.ReplaceAll(name, " ", "-"))
		if slugPattern.MatchString(candidate) {
			slug = candidate
		}
	}
	if explicitSlug != "" && !slugPattern.MatchString(explicitSlug) {
		return nil, common.NewFieldError("skill_slug_invalid", "slug")
	}
	if utf8.RuneCountInString(name) > 120 {
		return nil, common.NewFieldError("skill_name_too_long", "name")
	}
	if utf8.RuneCountInString(desc) > 500 {
		return nil, common.NewFieldError("skill_description_too_long", "description")
	}
	var starter *string
	if sp := strField("starter_prompt"); sp != "" {
		if utf8.RuneCountInString(sp) > 500 {
			return nil, common.NewFieldError("skill_starter_prompt_too_long", "starter_prompt")
		}
		starter = &sp
	}
	if guide == "" {
		return nil, common.NewFieldError("skill_guide_empty", "guide")
	}

	manifest := map[string]any{
		"name":        name,
		"description": desc,
	}
	if slug != "" {
		manifest["slug"] = slug
	}
	if starter != nil {
		manifest["starter_prompt"] = *starter
	}

	return &ParsedMarkdownSkill{
		Slug:          slug,
		Name:          name,
		Description:   desc,
		StarterPrompt: starter,
		Guide:         guide,
		Manifest:      manifest,
	}, nil
}

// ValidateAndInspectZip 严格校验 Zip 技能包（防路径穿越、防 ZipBomb、防符号链接）。
func ValidateAndInspectZip(data []byte) (*InspectedSkillZip, error) {
	if len(data) == 0 || len(data) > MaxSkillZipBytes {
		return nil, common.NewDomainError(http.StatusRequestEntityTooLarge, "skill_zip_too_large")
	}
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "skill_package_invalid")
	}
	if len(zr.File) > MaxSkillZipEntries {
		return nil, common.NewDomainError(http.StatusUnprocessableEntity, "skill_package_too_many_files")
	}

	var totalUncompressed uint64
	var guide string
	manifest := map[string]any{}
	var reqs []string

	for _, f := range zr.File {
		name := f.Name
		if strings.HasPrefix(name, "/") || strings.HasPrefix(name, `\`) || strings.Contains(name, "..") {
			return nil, common.NewMemberPathError("skill_package_unsafe_path", name)
		}
		clean := path.Clean(name)
		if clean == "." || strings.HasPrefix(clean, "../") {
			return nil, common.NewMemberPathError("skill_package_unsafe_path", name)
		}
		if f.Mode()&os.ModeSymlink != 0 {
			return nil, common.NewMemberPathError("skill_package_symlink_forbidden", name)
		}
		if f.FileInfo().IsDir() {
			continue
		}
		totalUncompressed += f.UncompressedSize64
		if totalUncompressed > MaxSkillUncompressed {
			return nil, common.NewDomainError(http.StatusUnprocessableEntity, "skill_package_uncompressed_limit")
		}

		lower := strings.ToLower(path.Base(clean))
		if lower == "skill.md" || lower == "manifest.json" || lower == "requirements.txt" {
			rc, err := f.Open()
			if err != nil {
				return nil, common.NewMemberPathError("skill_package_read_failed", name)
			}
			content, err := io.ReadAll(io.LimitReader(rc, 2*1024*1024))
			_ = rc.Close()
			if err != nil {
				return nil, common.NewMemberPathError("skill_package_read_failed", name)
			}
			switch lower {
			case "skill.md":
				if guide == "" {
					guide = string(content)
				}
			case "manifest.json":
				var m map[string]any
				if err := json.Unmarshal(content, &m); err != nil {
					return nil, common.NewMemberPathError("skill_manifest_invalid", name)
				}
				manifest = m
			case "requirements.txt":
				for _, line := range strings.Split(string(content), "\n") {
					t := strings.TrimSpace(line)
					if t != "" && !strings.HasPrefix(t, "#") {
						reqs = append(reqs, t)
					}
				}
			}
		}
	}

	if guide == "" {
		if parsed, ok := manifest["guide"].(string); ok {
			guide = parsed
		}
	}
	if strings.TrimSpace(guide) == "" {
		guide = "Skill package"
	}
	slug, _ := manifest["slug"].(string)
	sum := sha256.Sum256(data)
	return &InspectedSkillZip{
		Slug:         strings.TrimSpace(slug),
		Guide:        guide,
		Manifest:     manifest,
		SHA256:       hex.EncodeToString(sum[:]),
		Requirements: reqs,
	}, nil
}
