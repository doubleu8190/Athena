package file_test

import (
	file "athena-golang/src/file/service"
	"testing"
	"unicode/utf8"
)

func TestFileSafetyAndUTF8Slicing(t *testing.T) {
	if !file.IsSafeInlinePreviewMIME("image/png") || !file.IsSafeInlinePreviewMIME("image/webp") {
		t.Fatal("expected png/webp to be safe inline preview mime")
	}
	if file.IsSafeInlinePreviewMIME("image/svg+xml") || file.IsSafeInlinePreviewMIME("text/html") || file.IsSafeInlinePreviewMIME("application/pdf") {
		t.Fatal("svg/html/pdf must not be allowed for inline preview")
	}
	if !file.IsTextCandidate("notes.md", "application/octet-stream") {
		t.Fatal("expected .md to be recognized as text candidate")
	}

	raw := []byte("你好世界Athena")
	s1, next, more := file.SliceUTF8Bytes(raw, 0, 4) // 4 字节落在第二个汉字中间，应回退到 3 字节（"你"）
	if s1 != "你" || next != 3 || !more || !utf8.ValidString(s1) {
		t.Fatalf("unexpected utf8 slice1: s1=%q next=%d more=%v", s1, next, more)
	}
	s2, next2, more2 := file.SliceUTF8Bytes(raw, next, 100)
	if s2 != "好世界Athena" || next2 != len(raw) || more2 {
		t.Fatalf("unexpected utf8 slice2: s2=%q next=%d more=%v", s2, next2, more2)
	}
}
