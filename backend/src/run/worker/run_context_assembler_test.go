package worker

import (
	"testing"

	msgentity "athena-golang/src/message/entity"
	"athena-golang/src/config/typehandler"
)

func TestFilterByCutoffAndAfterSequence(t *testing.T) {
	msgs := []msgentity.ConversationMessageEntity{
		{ID: "m1", Sequence: 1},
		{ID: "m2", Sequence: 2},
		{ID: "m3", Sequence: 3},
	}
	cutoff := int64(2)
	filtered := filterByCutoff(msgs, &cutoff)
	if len(filtered) != 2 || filtered[1].ID != "m2" {
		t.Fatalf("unexpected cutoff result: %+v", filtered)
	}
	after := filterByAfterSequence(msgs, 1)
	if len(after) != 2 || after[0].ID != "m2" {
		t.Fatalf("unexpected after sequence result: %+v", after)
	}
}

func TestExtractPartsPlainText(t *testing.T) {
	parts := typehandler.JSONList{
		map[string]any{"type": "text", "text": "hello "},
		map[string]any{"type": "image", "file_id": "f1"},
		map[string]any{"type": "text", "text": "world"},
	}
	if got := extractPartsPlainText(parts); got != "hello world" {
		t.Fatalf("extractPartsPlainText = %q, want %q", got, "hello world")
	}
}
