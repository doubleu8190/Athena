package runtime

import (
	"archive/zip"
	"bytes"
	"io"
	"path"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"athena-golang/src/common"
	"golang.org/x/text/unicode/norm"

	"athena-golang/src/web"

	"gopkg.in/yaml.v3"
)

const (
	MaxMarkdownBytes    = 1024 * 1024
	MaxPackageZipBytes  = 25 * 1024 * 1024
	MaxZipEntries       = 500
	MaxUncompressedSize = 100 * 1024 * 1024
	maxPackageFileBytes = 25 * 1024 * 1024
)

var skillSlugRegex = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{1,63}$`)

type ParsedMarkdownSkill struct {
	Slug        string
	Name        string
	Description string
	Guide       string
	Warnings    []string
	metadata    map[string]any
}

// ParseMarkdownSkill 解析 SKILL.md（YAML frontmatter + Markdown 正文），对应 MarkdownSkillParser.java。
func ParseMarkdownSkill(filename string, raw []byte) (*ParsedMarkdownSkill, error) {
	if !strings.EqualFold(path.Ext(filename), ".md") {
		return nil, web.ErrUnprocessable("skill_markdown_filename_invalid")
	}
	if len(raw) == 0 || len(raw) > MaxMarkdownBytes || !utf8.Valid(raw) {
		return nil, web.ErrUnprocessable("skill_markdown_invalid")
	}
	text := strings.ReplaceAll(string(raw), "\r\n", "\n")
	text = strings.TrimPrefix(text, "\uFEFF")
	if strings.ContainsFunc(text, func(r rune) bool {
		return unicode.IsControl(r) && r != '\n' && r != '\t' && r != '\r'
	}) {
		return nil, web.ErrUnprocessable("skill_text_invalid")
	}

	var frontmatter map[string]any
	body := text
	if strings.HasPrefix(text, "---\n") {
		rest := text[4:]
		if idx := strings.Index(rest, "\n---\n"); idx >= 0 {
			yamlPart := rest[:idx]
			body = strings.TrimSpace(rest[idx+5:])
			if err := yaml.Unmarshal([]byte(yamlPart), &frontmatter); err != nil {
				return nil, web.ErrUnprocessable("skill_markdown_frontmatter_invalid")
			}
		} else if strings.HasSuffix(rest, "\n---") {
			yamlPart := strings.TrimSuffix(rest, "\n---")
			body = ""
			if err := yaml.Unmarshal([]byte(yamlPart), &frontmatter); err != nil {
				return nil, web.ErrUnprocessable("skill_markdown_frontmatter_invalid")
			}
		}
	}

	name := strings.TrimSpace(strFromMap(frontmatter, "name"))
	desc := strings.TrimSpace(strFromMap(frontmatter, "description"))
	slug := strings.TrimSpace(strFromMap(frontmatter, "slug"))
	for key, limit := range map[string]int{"name": 120, "description": 1000, "slug": 64} {
		if value := frontmatter[key]; value != nil {
			str, ok := value.(string)
			if !ok || utf8.RuneCountInString(strings.TrimSpace(str)) > limit {
				return nil, web.ErrUnprocessable("skill_markdown_frontmatter_invalid")
			}
		}
	}
	if slug != "" && !skillSlugRegex.MatchString(slug) {
		return nil, web.ErrUnprocessable("skill_slug_invalid")
	}
	if utf8.RuneCountInString(body) > 100000 {
		return nil, web.ErrUnprocessable("skill_guide_too_large")
	}
	if slug == "" {
		base := strings.TrimSuffix(path.Base(strings.ReplaceAll(filename, `\`, "/")), path.Ext(filename))
		slug = normalizeSlug(base)
		if slug == "" && name != "" {
			slug = normalizeSlug(name)
		}
	}
	if name == "" {
		name = slug
	}
	if strings.TrimSpace(body) == "" {
		return nil, web.ErrUnprocessable("skill_guide_empty")
	}
	return &ParsedMarkdownSkill{
		Slug:        slug,
		Name:        name,
		Description: desc,
		Guide:       body,
		Warnings:    []string{},
		metadata:    frontmatter,
	}, nil
}

// ValidateMarkdownContent applies the same limits to uploaded and edited skill guides.
func ValidateMarkdownContent(name, description, guide string) error {
	fields := []struct {
		value     string
		limit     int
		errorCode string
	}{
		{strings.TrimSpace(name), 120, "skill_name_invalid"},
		{strings.TrimSpace(description), 1000, "skill_description_invalid"},
		{guide, 100000, "skill_guide_invalid"},
	}
	for _, field := range fields {
		if strings.TrimSpace(field.value) == "" || utf8.RuneCountInString(field.value) > field.limit ||
			strings.ContainsFunc(field.value, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\r' && r != '\t' }) {
			return web.ErrUnprocessable(field.errorCode)
		}
	}
	return nil
}

type ParsedSkillPackage struct {
	Slug        string
	Name        string
	Description string
	Guide       string
	Manifest    map[string]any
	Resources   []string
	Scripts     []string
}

// ValidateMemberPath 校验技能包内成员相对路径（防路径遍历），对应 SkillPackageService.validateMemberPath。
func ValidateMemberPath(raw string, allowRoot bool) (string, error) {
	if !utf8.ValidString(raw) || utf8.RuneCountInString(raw) > 240 ||
		strings.ContainsAny(raw, "\\:") || strings.ContainsFunc(raw, unicode.IsControl) {
		return "", web.ErrUnprocessable("skill_zip_path_invalid")
	}
	if allowRoot {
		raw = strings.TrimSuffix(raw, "/")
		if raw == "" {
			return "", nil
		}
	}
	for _, segment := range strings.Split(raw, "/") {
		if segment == "" || segment == "." || segment == ".." {
			return "", web.ErrUnprocessable("skill_zip_path_invalid")
		}
	}
	return raw, nil
}

// ParseSkillPackage 解析并校验技能 ZIP 包，对应 SkillPackageService.java。
func ParseSkillPackage(zipBytes []byte) (*ParsedSkillPackage, error) {
	if len(zipBytes) == 0 || len(zipBytes) > MaxPackageZipBytes {
		return nil, web.ErrUnprocessable("skill_package_invalid")
	}
	zr, err := zip.NewReader(bytes.NewReader(zipBytes), int64(len(zipBytes)))
	if err != nil || len(zr.File) == 0 || len(zr.File) > MaxZipEntries {
		return nil, web.ErrUnprocessable("skill_package_invalid")
	}
	var totalUncompressed int64
	var skillMD []byte
	resources := []string{}
	scripts := []string{}
	files := []map[string]any{}
	seen := map[string]bool{}
	members := map[string]bool{}
	for _, f := range zr.File {
		info := f.FileInfo()
		memberPath, err := ValidateMemberPath(f.Name, info.IsDir())
		if err != nil {
			return nil, err
		}
		if info.IsDir() {
			continue
		}
		if !info.Mode().IsRegular() {
			return nil, web.ErrUnprocessable("skill_zip_path_invalid")
		}
		rc, err := f.Open()
		if err != nil {
			return nil, web.ErrUnprocessable("skill_zip_invalid")
		}
		limit := min(int64(maxPackageFileBytes), MaxUncompressedSize-totalUncompressed)
		data, err := io.ReadAll(io.LimitReader(rc, limit+1))
		_ = rc.Close()
		size := int64(len(data))
		if size > limit {
			return nil, web.ErrUnprocessable("skill_package_too_large")
		}
		if err != nil {
			return nil, web.ErrUnprocessable("skill_zip_invalid")
		}
		totalUncompressed += size
		if f.CompressedSize64 > 0 && float64(size)/float64(f.CompressedSize64) > 1000 {
			return nil, web.ErrUnprocessable("skill_zip_ratio_exceeded")
		}

		root, _, nested := strings.Cut(memberPath, "/")
		if ignoredPackageMetadata(memberPath, root, nested) {
			continue
		}
		normalized := strings.ToLower(norm.NFC.String(memberPath))
		if seen[normalized] {
			return nil, web.ErrUnprocessable("skill_zip_path_duplicate")
		}
		seen[normalized] = true
		if memberPath == "SKILL.md" {
			skillMD = data
		} else if !nested || (root != "scripts" && root != "templates" && root != "references") {
			return nil, web.ErrUnprocessable("skill_zip_path_unsupported")
		} else if root != "scripts" {
			resources = append(resources, memberPath)
		}
		members[memberPath] = true
		files = append(files, map[string]any{
			"path": memberPath, "size_bytes": size, "sha256": common.SHA256HexBytes(data),
			"text": utf8.Valid(data) && !bytes.ContainsRune(data, 0),
		})
	}
	if skillMD == nil {
		return nil, web.ErrUnprocessable("skill_entry_missing")
	}
	if totalUncompressed > 200*int64(len(zipBytes)) {
		return nil, web.ErrUnprocessable("skill_zip_ratio_exceeded")
	}
	parsed, err := ParseMarkdownSkill("SKILL.md", skillMD)
	if err != nil {
		return nil, err
	}
	if parsed.metadata == nil {
		return nil, web.ErrUnprocessable("skill_frontmatter_missing")
	}
	if strFromMap(parsed.metadata, "slug") == "" || !skillSlugRegex.MatchString(parsed.Slug) {
		return nil, web.ErrUnprocessable("skill_slug_invalid")
	}
	if strings.TrimSpace(strFromMap(parsed.metadata, "name")) == "" || parsed.Description == "" {
		return nil, web.ErrUnprocessable("skill_markdown_frontmatter_invalid")
	}
	definitions, dependencies, err := packageDeclarations(parsed.metadata, members)
	if err != nil {
		return nil, err
	}
	for _, script := range definitions {
		scripts = append(scripts, script["path"].(string))
	}
	manifest := map[string]any{
		"version": 1, "slug": parsed.Slug, "guide": parsed.Guide,
		"name": parsed.Name, "description": parsed.Description,
		"scripts": definitions, "dependencies": dependencies,
		"files": files, "resources": resources,
	}
	return &ParsedSkillPackage{
		Slug:        parsed.Slug,
		Name:        parsed.Name,
		Description: parsed.Description,
		Guide:       parsed.Guide,
		Manifest:    manifest,
		Resources:   resources,
		Scripts:     scripts,
	}, nil
}

func ignoredPackageMetadata(memberPath, root string, nested bool) bool {
	if root == "__MACOSX" || (!nested && (strings.EqualFold(root, "README.md") || strings.EqualFold(root, "requirements.txt"))) {
		return true
	}
	for _, segment := range strings.Split(memberPath, "/") {
		if segment == ".DS_Store" || strings.HasPrefix(segment, "._") {
			return true
		}
	}
	return false
}

func supportedScriptExtension(scriptPath string) bool {
	switch strings.ToLower(path.Ext(scriptPath)) {
	case ".py", ".sh", ".bash", ".js", ".mjs", ".cjs":
		return true
	}
	return false
}

func packageDeclarations(metadata map[string]any, members map[string]bool) ([]map[string]any, []string, error) {
	scripts := []map[string]any{}
	seen := map[string]bool{}
	if raw := metadata["scripts"]; raw != nil {
		items, ok := raw.([]any)
		if !ok {
			return nil, nil, web.ErrUnprocessable("skill_scripts_invalid")
		}
		for _, item := range items {
			script, ok := item.(map[string]any)
			if !ok {
				return nil, nil, web.ErrUnprocessable("skill_scripts_invalid")
			}
			scriptPath, err := ValidateMemberPath(strings.TrimSpace(strFromMap(script, "path")), false)
			if err != nil || !strings.HasPrefix(scriptPath, "scripts/") || !supportedScriptExtension(scriptPath) {
				return nil, nil, web.ErrUnprocessable("skill_script_path_invalid")
			}
			if !members[scriptPath] {
				return nil, nil, web.ErrUnprocessable("skill_script_missing")
			}
			if seen[scriptPath] {
				return nil, nil, web.ErrUnprocessable("skill_script_duplicate")
			}
			seen[scriptPath] = true
			label := strings.TrimSpace(strFromMap(script, "label"))
			purpose := strings.TrimSpace(strFromMap(script, "purpose"))
			if label == "" || purpose == "" || utf8.RuneCountInString(label) > 160 || utf8.RuneCountInString(purpose) > 1000 {
				return nil, nil, web.ErrUnprocessable("skill_scripts_invalid")
			}
			params, ok := script["parameters"].(map[string]any)
			if !ok {
				params = map[string]any{"type": "object", "properties": map[string]any{}}
			}
			if kind, ok := params["type"]; ok && kind != "object" {
				return nil, nil, web.ErrUnprocessable("skill_parameter_schema_invalid")
			}
			scripts = append(scripts, map[string]any{"path": scriptPath, "label": label, "purpose": purpose, "parameters": params})
		}
	}
	dependencies := []string{}
	if raw := metadata["dependencies"]; raw != nil {
		items, ok := raw.([]any)
		if !ok {
			return nil, nil, web.ErrUnprocessable("skill_dependencies_invalid")
		}
		for _, item := range items {
			dep, ok := item.(string)
			if !ok || strings.TrimSpace(dep) == "" || utf8.RuneCountInString(dep) > 256 {
				return nil, nil, web.ErrUnprocessable("skill_dependencies_invalid")
			}
			dependencies = append(dependencies, strings.TrimSpace(dep))
		}
	}
	return scripts, dependencies, nil
}

// ReadZipMember 读取技能包内指定相对路径文件内容。
func ReadZipMember(zipBytes []byte, memberPath string, maxBytes int64) ([]byte, error) {
	safePath, err := ValidateMemberPath(memberPath, false)
	if err != nil {
		return nil, err
	}
	zr, err := zip.NewReader(bytes.NewReader(zipBytes), int64(len(zipBytes)))
	if err != nil {
		return nil, web.ErrUnprocessable("skill_package_invalid")
	}
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		p, err := ValidateMemberPath(f.Name, false)
		if err != nil {
			continue
		}
		if p == safePath {
			rc, err := f.Open()
			if err != nil {
				return nil, web.ErrUnprocessable("skill_resource_unreadable")
			}
			defer rc.Close()
			data, err := io.ReadAll(io.LimitReader(rc, maxBytes+1))
			if err != nil {
				return nil, web.ErrUnprocessable("skill_resource_unreadable")
			}
			if int64(len(data)) > maxBytes {
				return nil, web.ErrUnprocessable("skill_resource_too_large")
			}
			return data, nil
		}
	}
	return nil, web.ErrNotFound("skill_resource_not_found")
}

func strFromMap(m map[string]any, key string) string {
	if m == nil {
		return ""
	}
	if s, ok := m[key].(string); ok {
		return s
	}
	return ""
}

func normalizeSlug(raw string) string {
	s := strings.ToLower(strings.TrimSpace(raw))
	var sb strings.Builder
	for _, r := range s {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			sb.WriteRune(r)
		} else if r == ' ' || r == '.' {
			sb.WriteByte('-')
		}
	}
	out := strings.Trim(sb.String(), "-_")
	if len(out) > 64 {
		out = out[:64]
	}
	return out
}
