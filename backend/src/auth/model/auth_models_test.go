package model

import "testing"

func TestSHA256Hex(t *testing.T) {
	if got := SHA256Hex("abc"); len(got) != 64 {
		t.Fatalf("unexpected hash length: %q", got)
	}
}
