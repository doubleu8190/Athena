package runtime

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"

	"athena-golang/src/config/typehandler"
	skillentity "athena-golang/src/skill/entity"
	skillrepository "athena-golang/src/skill/repository"
	"athena-golang/src/web"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func makeSkillZip(t *testing.T, files map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range files {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestParseMarkdownSkillAndValidate(t *testing.T) {
	// Invalid extension / empty / control char / bad frontmatter / invalid slug / empty body
	if _, err := ParseMarkdownSkill("a.txt", []byte("hi")); err == nil {
		t.Fatal("expected ext error")
	}
	if _, err := ParseMarkdownSkill("a.md", nil); err == nil {
		t.Fatal("expected empty error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("hi\x01there")); err == nil {
		t.Fatal("expected control char error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("---\n: bad: [yaml\n---\nbody")); err == nil {
		t.Fatal("expected yaml error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("---\nslug: BAD SLUG!\n---\nbody")); err == nil {
		t.Fatal("expected slug error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("---\nname: 123\n---\nbody")); err == nil {
		t.Fatal("expected non-string name error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte("---\nname: OnlyFM\n---")); err == nil {
		t.Fatal("expected empty body error")
	}
	if _, err := ParseMarkdownSkill("a.md", []byte(strings.Repeat("x", 100001))); err == nil {
		t.Fatal("expected guide too large error")
	}

	// Valid without frontmatter (slug derived from filename)
	p1, err := ParseMarkdownSkill("My Skill.md", []byte("\uFEFF# Hello\r\nWorld"))
	if err != nil || p1.Slug != "my-skill" || p1.Name != "my-skill" || p1.Guide != "# Hello\nWorld" {
		t.Fatalf("unexpected p1: %+v %v", p1, err)
	}

	// Valid with frontmatter
	md := "---\nslug: demo-skill\nname: Demo Skill\ndescription: Does demo\n---\nUse this skill."
	p2, err := ParseMarkdownSkill("SKILL.md", []byte(md))
	if err != nil || p2.Slug != "demo-skill" || p2.Name != "Demo Skill" || p2.Description != "Does demo" {
		t.Fatalf("unexpected p2: %+v %v", p2, err)
	}

	// ValidateMarkdownContent
	if err := ValidateMarkdownContent("Name", "Desc", "Guide"); err != nil {
		t.Fatalf("valid markdown failed: %v", err)
	}
	if err := ValidateMarkdownContent("", "Desc", "Guide"); err == nil {
		t.Fatal("expected name invalid")
	}
	if err := ValidateMarkdownContent("Name", "", "Guide"); err == nil {
		t.Fatal("expected desc invalid")
	}
	if err := ValidateMarkdownContent("Name", "Desc", "bad\x02guide"); err == nil {
		t.Fatal("expected guide control char invalid")
	}

	// normalizeSlug long string
	if got := normalizeSlug(strings.Repeat("a", 80)); len(got) != 64 {
		t.Fatalf("normalizeSlug len = %d", len(got))
	}
}

func TestParseSkillPackageAndReadZipMember(t *testing.T) {
	// ValidateMemberPath
	if p, err := ValidateMemberPath("scripts/run.py", false); err != nil || p != "scripts/run.py" {
		t.Fatalf("valid path failed: %q %v", p, err)
	}
	if p, err := ValidateMemberPath("/", true); err != nil || p != "" {
		t.Fatalf("allowRoot failed: %q %v", p, err)
	}
	for _, bad := range []string{"../a", "a\\b", "a:b", "a/./b", "/abs", "a\x00b"} {
		if _, err := ValidateMemberPath(bad, false); err == nil {
			t.Fatalf("expected invalid path for %q", bad)
		}
	}

	// Invalid zip
	if _, err := ParseSkillPackage(nil); err == nil {
		t.Fatal("expected empty zip error")
	}
	if _, err := ParseSkillPackage([]byte("not a zip")); err == nil {
		t.Fatal("expected invalid zip error")
	}

	// Missing SKILL.md
	zNoSkill := makeSkillZip(t, map[string]string{"README.md": "hi", "__MACOSX/._x": "x", "templates/.DS_Store": "x"})
	if _, err := ParseSkillPackage(zNoSkill); err == nil {
		t.Fatal("expected skill_entry_missing")
	}

	// Unsupported path
	zBadPath := makeSkillZip(t, map[string]string{"SKILL.md": "---\nslug: s1\nname: S1\ndescription: D\n---\nBody", "other/file.txt": "x"})
	if _, err := ParseSkillPackage(zBadPath); err == nil {
		t.Fatal("expected skill_zip_path_unsupported")
	}

	// Missing frontmatter
	zNoFM := makeSkillZip(t, map[string]string{"SKILL.md": "Just body"})
	if _, err := ParseSkillPackage(zNoFM); err == nil {
		t.Fatal("expected skill_frontmatter_missing")
	}

	// Invalid scripts declarations (missing file, duplicate, bad params)
	zMissingScript := makeSkillZip(t, map[string]string{
		"SKILL.md": "---\nslug: s1\nname: S1\ndescription: D\nscripts:\n  - path: scripts/run.py\n    label: Run\n    purpose: Test\n---\nBody",
	})
	if _, err := ParseSkillPackage(zMissingScript); err == nil {
		t.Fatal("expected skill_script_missing")
	}

	zBadDeps := makeSkillZip(t, map[string]string{
		"SKILL.md": "---\nslug: s1\nname: S1\ndescription: D\ndependencies: not-a-list\n---\nBody",
	})
	if _, err := ParseSkillPackage(zBadDeps); err == nil {
		t.Fatal("expected skill_dependencies_invalid")
	}

	// Valid complete package
	validZip := makeSkillZip(t, map[string]string{
		"README.md":            "ignored",
		"requirements.txt":     "ignored",
		"SKILL.md":             "---\nslug: demo-pkg\nname: Demo Pkg\ndescription: Full package\nscripts:\n  - path: scripts/run.py\n    label: Run\n    purpose: Run task\n    parameters:\n      type: object\n      properties:\n        x:\n          type: string\ndependencies:\n  - requests>=2.0\n---\nGuide body",
		"scripts/run.py":       "print('hi')",
		"templates/t.txt":      "hello template",
		"references/notes.md":  "ref",
	})
	parsed, err := ParseSkillPackage(validZip)
	if err != nil {
		t.Fatalf("ParseSkillPackage failed: %v", err)
	}
	if parsed.Slug != "demo-pkg" || len(parsed.Scripts) != 1 || len(parsed.Resources) != 2 {
		t.Fatalf("unexpected parsed package: %+v", parsed)
	}

	// ReadZipMember
	data, err := ReadZipMember(validZip, "templates/t.txt", 1024)
	if err != nil || string(data) != "hello template" {
		t.Fatalf("ReadZipMember failed: %q %v", string(data), err)
	}
	if _, err := ReadZipMember(validZip, "templates/t.txt", 2); err == nil {
		t.Fatal("expected skill_resource_too_large")
	}
	if _, err := ReadZipMember(validZip, "templates/missing.txt", 1024); err == nil {
		t.Fatal("expected skill_resource_not_found")
	}
	if _, err := ReadZipMember(validZip, "../bad", 1024); err == nil {
		t.Fatal("expected path invalid")
	}
	if _, err := ReadZipMember([]byte("bad"), "a.txt", 1024); err == nil {
		t.Fatal("expected invalid zip")
	}
}

type srRes struct{ n int64 }

func (r srRes) LastInsertId() (int64, error) { return 0, nil }
func (r srRes) RowsAffected() (int64, error) { return r.n, nil }

type srRows struct{}

func (r *srRows) Columns() []string         { return nil }
func (r *srRows) Close() error              { return nil }
func (r *srRows) Next([]driver.Value) error { return io.EOF }

var srOnce sync.Once

type srDrv struct{}

func (d *srDrv) Open(string) (driver.Conn, error) { return &srConn{}, nil }

type srConn struct{}

func (c *srConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *srConn) Close() error                        { return nil }
func (c *srConn) Begin() (driver.Tx, error)           { return &srTx{}, nil }
func (c *srConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &srTx{}, nil
}
func (c *srConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return srRes{n: 1}, nil
}
func (c *srConn) QueryContext(context.Context, string, []driver.NamedValue) (driver.Rows, error) {
	return &srRows{}, nil
}

type srTx struct{}

func (t *srTx) Commit() error   { return nil }
func (t *srTx) Rollback() error { return nil }

func TestSkillScriptExecutor(t *testing.T) {
	if inferScriptRuntime("scripts/a.sh") != "bash" ||
		inferScriptRuntime("scripts/a.js") != "node" ||
		inferScriptRuntime("scripts/a.py") != "python" {
		t.Fatalf("inferScriptRuntime unexpected")
	}

	// Nil deps -> unavailable
	execNil := NewSkillScriptExecutor(nil, nil, nil)
	if _, err := execNil.Execute(context.Background(), "r1", "s1", "u1", "tc1", nil, nil, "scripts/a.py", nil, nil); err == nil {
		t.Fatal("expected sandbox_unavailable")
	}

	srOnce.Do(func() { sql.Register("skill_rt_mock_pg", &srDrv{}) })
	sqlDB, _ := sql.Open("skill_rt_mock_pg", "dsn")
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	em := skillrepository.NewSkillExecutionRepository(db)
	store := newTestMemStorage(t)
	objKey := "skills/demo.zip"
	zipBytes := makeSkillZip(t, map[string]string{"scripts/run.py": "print(1)"})
	if err := store.PutBytes(context.Background(), objKey, zipBytes, "application/zip"); err != nil {
		t.Fatal(err)
	}

	sk := &skillentity.SkillEntity{ID: "sk1"}
	ver := &skillentity.SkillVersionEntity{
		ID:        "v1",
		ObjectKey: &objKey,
		Manifest:  typehandler.JSONMap{"scripts": []any{map[string]any{"path": "scripts/run.py"}}},
	}

	// Success case (with stdout, stderr, artifacts)
	exec := NewSkillScriptExecutor(em, store, func(_ context.Context, _, rt string, _ []byte, ep string, _ map[string]any, _, _, _ string, _ []string) (string, string, int, []map[string]any, error) {
		if rt != "python" || ep != "scripts/run.py" {
			t.Fatalf("unexpected rt=%s ep=%s", rt, ep)
		}
		return "hello out", "warn err", 0, []map[string]any{{"name": "out.csv"}}, nil
	})
	out, err := exec.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, ver, "scripts/run.py", map[string]any{"a": 1}, []string{"f1"})
	if err != nil || out.Status != "succeeded" || out.ExitCode != 0 || len(out.Artifacts) != 1 {
		t.Fatalf("Execute succeeded failed: %+v %v", out, err)
	}

	// Validation errors
	if _, err := exec.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, nil, "scripts/run.py", nil, nil); err == nil {
		t.Fatal("expected skill_package_missing")
	}
	if _, err := exec.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, ver, "bad.txt", nil, nil); err == nil {
		t.Fatal("expected skill_script_path_invalid")
	}
	if _, err := exec.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, ver, "scripts/undeclared.py", nil, nil); err == nil {
		t.Fatal("expected skill_script_not_found")
	}

	// Nonzero exit & large log truncation
	execNonZero := NewSkillScriptExecutor(em, store, func(context.Context, string, string, []byte, string, map[string]any, string, string, string, []string) (string, string, int, []map[string]any, error) {
		return strings.Repeat("x", 600*1024), "", 2, nil, nil
	})
	out2, err := execNonZero.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, ver, "scripts/run.py", nil, nil)
	if err != nil || out2.Status != "failed" || out2.ExitCode != 2 {
		t.Fatalf("nonzero exit failed: %+v %v", out2, err)
	}

	// Sandbox domain error
	execErr := NewSkillScriptExecutor(em, store, func(context.Context, string, string, []byte, string, map[string]any, string, string, string, []string) (string, string, int, []map[string]any, error) {
		return "", "boom", 1, nil, web.ErrServiceUnavailable("sandbox_timeout")
	})
	if _, err := execErr.Execute(context.Background(), "r1", "s1", "u1", "tc1", sk, ver, "scripts/run.py", nil, nil); err == nil {
		t.Fatal("expected sandbox_timeout error")
	}
}
