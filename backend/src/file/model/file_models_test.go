package model

import (
	"testing"
	"time"

	"athena-golang/src/file/entity"
)

func TestFileModels(t *testing.T) {
	resp := SessionFileResponseFromEntity(&entity.SessionFileEntity{
		ID: "f1", SessionID: "s1", Source: "upload", Filename: "a.txt", MimeType: "text/plain", SizeBytes: 5, CreatedAt: time.Now(),
	})
	if resp.ID != "f1" || resp.Filename != "a.txt" {
		t.Fatalf("SessionFileResponseFromEntity unexpected: %+v", resp)
	}
}
