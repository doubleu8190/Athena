package typehandler

import "testing"

func TestJSONBEmptyValueBranches(t *testing.T) {
	var m JSONMap
	if _, err := m.Value(); err != nil {
		t.Fatalf("nil JSONMap.Value failed: %v", err)
	}
	var l JSONList
	if _, err := l.Value(); err != nil {
		t.Fatalf("nil JSONList.Value failed: %v", err)
	}
	var sl StringList
	if _, err := sl.Value(); err != nil {
		t.Fatalf("nil StringList.Value failed: %v", err)
	}
}
