package skillrt_test

import (
	"archive/zip"
	skillrt "athena-golang/src/skill/runtime"
	"bytes"
	"testing"

	"athena-golang/src/common"
)

func TestParseMarkdownSkill(t *testing.T) {
	raw := "---\nslug: sql-helper\nname: SQL 助手\ndescription: 生成安全 SQL\nstarter_prompt: 帮我写一条查询\n---\n# 使用指南\n请遵循只读原则。"
	parsed, err := skillrt.ParseMarkdownSkill(raw)
	if err != nil {
		t.Fatalf("unexpected parse error: %v", err)
	}
	if parsed.Slug != "sql-helper" || parsed.Name != "SQL 助手" || parsed.Guide == "" {
		t.Fatalf("unexpected parsed result: %+v", parsed)
	}

	// 非法 slug 应返回带 field="slug" 的 DomainError
	bad := "---\nslug: Bad Slug!\n---\nbody"
	_, err = skillrt.ParseMarkdownSkill(bad)
	de, ok := common.AsDomainError(err)
	if !ok || de.Field != "slug" {
		t.Fatalf("expected field=slug error, got %v", err)
	}
}

func TestValidateAndInspectZip(t *testing.T) {
	// 1. 合法 Zip 包
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	f1, _ := zw.Create("SKILL.md")
	_, _ = f1.Write([]byte("# 薪资计算"))
	f2, _ := zw.Create("manifest.json")
	_, _ = f2.Write([]byte(`{"slug":"payroll-calc","name":"薪资计算"}`))
	_ = zw.Close()

	inspected, err := skillrt.ValidateAndInspectZip(buf.Bytes())
	if err != nil {
		t.Fatalf("expected valid zip: %v", err)
	}
	if inspected.Slug != "payroll-calc" || len(inspected.SHA256) != 64 {
		t.Fatalf("unexpected inspected zip: %+v", inspected)
	}

	// 2. 拦截 ZipSlip 路径穿越
	var badBuf bytes.Buffer
	bw := zip.NewWriter(&badBuf)
	bf, _ := bw.Create("../../etc/passwd")
	_, _ = bf.Write([]byte("evil"))
	_ = bw.Close()

	if _, err := skillrt.ValidateAndInspectZip(badBuf.Bytes()); err == nil {
		t.Fatal("expected ZipSlip error")
	}
}
