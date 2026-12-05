package entity

import "testing"

func TestMessageEntityTableNames(t *testing.T) {
	if (ConversationMessageEntity{}).TableName() != "conversation_messages" {
		t.Fatalf("unexpected table name")
	}
	if (ExecutionMessageEntity{}).TableName() != "execution_messages" {
		t.Fatalf("unexpected table name")
	}
}
