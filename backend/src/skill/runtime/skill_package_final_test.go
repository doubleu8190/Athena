package runtime

import (
	"archive/zip"
	"bytes"
	"strings"
	"testing"
)

func makeSkillZipEntries(t *testing.T, entries map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range entries {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = w.Write([]byte(content))
	}
	_ = zw.Close()
	return buf.Bytes()
}

func TestSkillPackageAndParserFinalBranches(t *testing.T) {
	// ParseSkillPackage error branches
	if _, err := ParseSkillPackage(nil); err == nil {
		t.Fatal("expected invalid on nil zip")
	}
	if _, err := ParseSkillPackage([]byte("not-a-zip")); err == nil {
		t.Fatal("expected invalid on bad zip")
	}
	// Missing SKILL.md
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{"references/a.txt": "hi"})); err == nil {
		t.Fatal("expected skill_entry_missing")
	}
	// Unsupported path outside scripts/templates/references
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{
		"SKILL.md":  "---\nslug: s1\nname: N\ndescription: D\n---\nBody",
		"other/a.x": "x",
	})); err == nil {
		t.Fatal("expected skill_zip_path_unsupported")
	}
	// Duplicate case-insensitive path
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{
		"SKILL.md":         "---\nslug: s1\nname: N\ndescription: D\n---\nBody",
		"references/a.txt": "1",
		"references/A.txt": "2",
	})); err == nil {
		t.Fatal("expected skill_zip_path_duplicate")
	}
	// Missing frontmatter / missing slug / missing description
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{
		"SKILL.md": "Just body without frontmatter",
	})); err == nil {
		t.Fatal("expected skill_frontmatter_missing")
	}
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{
		"SKILL.md": "---\nname: N\ndescription: D\n---\nBody",
	})); err == nil {
		t.Fatal("expected skill_slug_invalid")
	}
	if _, err := ParseSkillPackage(makeSkillZipEntries(t, map[string]string{
		"SKILL.md": "---\nslug: s1\nname: N\n---\nBody",
	})); err == nil {
		t.Fatal("expected skill_markdown_frontmatter_invalid")
	}

	// packageDeclarations error branches
	for _, md := range []string{
		"---\nslug: s1\nname: N\ndescription: D\nscripts: bad\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - bad_item\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/bad.exe\n    label: L\n    purpose: P\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/missing.py\n    label: L\n    purpose: P\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/a.py\n    label: L\n    purpose: P\n  - path: scripts/a.py\n    label: L\n    purpose: P\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/a.py\n    label: \"\"\n    purpose: P\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/a.py\n    label: L\n    purpose: P\n    parameters:\n      type: string\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\ndependencies: bad\n---\nBody",
		"---\nslug: s1\nname: N\ndescription: D\ndependencies:\n  - \"\"\n---\nBody",
	} {
		z := makeSkillZipEntries(t, map[string]string{
			"SKILL.md":     md,
			"scripts/a.py": "print(1)",
		})
		if _, err := ParseSkillPackage(z); err == nil {
			t.Fatalf("expected error for manifest:\n%s", md)
		}
	}

	// Valid package with __MACOSX, .DS_Store, README.md, dependencies, .sh script, template resource
	goodZip := makeSkillZipEntries(t, map[string]string{
		"SKILL.md":          "---\nslug: s1\nname: N\ndescription: D\nscripts:\n  - path: scripts/run.sh\n    label: Run\n    purpose: Test\ndependencies:\n  - requests>=2\n---\nBody",
		"scripts/run.sh":    "echo hi",
		"templates/t.txt":   "tpl",
		"README.md":         "ignored",
		"__MACOSX/._foo":    "ignored",
		"templates/.DS_Store": "ignored",
	})
	pkg, err := ParseSkillPackage(goodZip)
	if err != nil || len(pkg.Scripts) != 1 || len(pkg.Resources) != 1 {
		t.Fatalf("expected valid pkg, got %+v %v", pkg, err)
	}

	// ReadZipMember edges: invalid path, bad zip, too large, not found
	if _, err := ReadZipMember(goodZip, "../bad", 100); err == nil {
		t.Fatal("expected invalid path")
	}
	if _, err := ReadZipMember([]byte("bad"), "templates/t.txt", 100); err == nil {
		t.Fatal("expected bad zip")
	}
	if _, err := ReadZipMember(goodZip, "templates/t.txt", 1); err == nil {
		t.Fatal("expected skill_resource_too_large")
	}
	if _, err := ReadZipMember(goodZip, "templates/missing.txt", 100); err == nil {
		t.Fatal("expected skill_resource_not_found")
	}

	// supportedScriptExtension & ParseMarkdownSkill trailing ---
	if !supportedScriptExtension("a.mjs") || supportedScriptExtension("a.rb") {
		t.Fatal("supportedScriptExtension unexpected")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("---\nname: N\n---")); err == nil {
		t.Fatal("expected skill_guide_empty when only frontmatter")
	}
	if len(normalizeSlug(strings.Repeat("a", 80))) != 64 {
		t.Fatal("normalizeSlug truncation unexpected")
	}
}
