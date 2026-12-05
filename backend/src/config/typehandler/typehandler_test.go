package typehandler

import (
	"testing"
)

func TestJSONRaw(t *testing.T) {
	var j JSONRaw
	if v, err := j.Value(); err != nil || v != nil {
		t.Fatalf("empty Value: %v %v", v, err)
	}
	if b, err := j.MarshalJSON(); err != nil || string(b) != "null" {
		t.Fatalf("empty MarshalJSON: %s %v", b, err)
	}
	if err := j.Scan([]byte(`{"a":1}`)); err != nil || string(j) != `{"a":1}` {
		t.Fatalf("Scan bytes: %s %v", j, err)
	}
	if v, err := j.Value(); err != nil || v != `{"a":1}` {
		t.Fatalf("Value: %v %v", v, err)
	}
	if b, err := j.MarshalJSON(); err != nil || string(b) != `{"a":1}` {
		t.Fatalf("MarshalJSON: %s %v", b, err)
	}
	if err := j.Scan(`{"b":2}`); err != nil || string(j) != `{"b":2}` {
		t.Fatalf("Scan string: %s %v", j, err)
	}
	if err := j.Scan(nil); err != nil || j != nil {
		t.Fatalf("Scan nil: %v %v", j, err)
	}
	if err := j.Scan(123); err == nil {
		t.Fatalf("expected error on unsupported type")
	}
	if err := j.UnmarshalJSON([]byte(`[1,2]`)); err != nil || string(j) != `[1,2]` {
		t.Fatalf("UnmarshalJSON: %s %v", j, err)
	}
	var nilPtr *JSONRaw
	if err := nilPtr.UnmarshalJSON([]byte(`{}`)); err == nil {
		t.Fatalf("expected error on nil receiver")
	}
	if j.GormDataType() != "jsonb" {
		t.Fatalf("GormDataType = %s", j.GormDataType())
	}
}

func TestJSONMap(t *testing.T) {
	var m JSONMap
	if v, err := m.Value(); err != nil || v != nil {
		t.Fatalf("nil Value: %v %v", v, err)
	}
	m = JSONMap{"k": "v"}
	if v, err := m.Value(); err != nil || v != `{"k":"v"}` {
		t.Fatalf("Value: %v %v", v, err)
	}
	if err := m.Scan([]byte(`{"x":1}`)); err != nil || m["x"] != float64(1) {
		t.Fatalf("Scan bytes: %+v %v", m, err)
	}
	if err := m.Scan(`{"y":"ok"}`); err != nil || m["y"] != "ok" {
		t.Fatalf("Scan string: %+v %v", m, err)
	}
	if err := m.Scan([]byte{}); err != nil || m != nil {
		t.Fatalf("Scan empty: %+v %v", m, err)
	}
	if err := m.Scan(nil); err != nil || m != nil {
		t.Fatalf("Scan nil: %+v %v", m, err)
	}
	if err := m.Scan(123); err == nil {
		t.Fatalf("expected error on int scan")
	}
	if err := m.Scan("{bad"); err == nil {
		t.Fatalf("expected error on bad json")
	}
	if m.GormDataType() != "jsonb" {
		t.Fatalf("GormDataType = %s", m.GormDataType())
	}
}

func TestJSONList(t *testing.T) {
	var l JSONList
	if v, err := l.Value(); err != nil || v != nil {
		t.Fatalf("nil Value: %v %v", v, err)
	}
	l = JSONList{"a", 1}
	if v, err := l.Value(); err != nil || v != `["a",1]` {
		t.Fatalf("Value: %v %v", v, err)
	}
	if err := l.Scan([]byte(`["x"]`)); err != nil || len(l) != 1 {
		t.Fatalf("Scan bytes: %+v %v", l, err)
	}
	if err := l.Scan(`["y","z"]`); err != nil || len(l) != 2 {
		t.Fatalf("Scan string: %+v %v", l, err)
	}
	if err := l.Scan(""); err != nil || l != nil {
		t.Fatalf("Scan empty: %+v %v", l, err)
	}
	if err := l.Scan(nil); err != nil || l != nil {
		t.Fatalf("Scan nil: %+v %v", l, err)
	}
	if err := l.Scan(123); err == nil {
		t.Fatalf("expected error on int scan")
	}
	if err := l.Scan("[bad"); err == nil {
		t.Fatalf("expected error on bad json")
	}
	if l.GormDataType() != "jsonb" {
		t.Fatalf("GormDataType = %s", l.GormDataType())
	}
}

func TestStringList(t *testing.T) {
	var s StringList
	if v, err := s.Value(); err != nil || v != nil {
		t.Fatalf("nil Value: %v %v", v, err)
	}
	s = StringList{"a", "b"}
	if v, err := s.Value(); err != nil || v != `["a","b"]` {
		t.Fatalf("Value: %v %v", v, err)
	}
	if err := s.Scan([]byte(`["x"]`)); err != nil || len(s) != 1 {
		t.Fatalf("Scan bytes: %+v %v", s, err)
	}
	if err := s.Scan(`["y"]`); err != nil || len(s) != 1 {
		t.Fatalf("Scan string: %+v %v", s, err)
	}
	if err := s.Scan(""); err != nil || s != nil {
		t.Fatalf("Scan empty: %+v %v", s, err)
	}
	if err := s.Scan(nil); err != nil || s != nil {
		t.Fatalf("Scan nil: %+v %v", s, err)
	}
	if err := s.Scan(123); err == nil {
		t.Fatalf("expected error on int scan")
	}
	if err := s.Scan("[bad"); err == nil {
		t.Fatalf("expected error on bad json")
	}
	if s.GormDataType() != "jsonb" {
		t.Fatalf("GormDataType = %s", s.GormDataType())
	}
}

func TestPgVector(t *testing.T) {
	empty := NewPgVector(nil)
	if empty.Valid || empty.Slice() != nil {
		t.Fatalf("expected invalid empty PgVector")
	}
	if v, err := empty.Value(); err != nil || v != nil {
		t.Fatalf("empty Value: %v %v", v, err)
	}
	vec := NewPgVector([]float32{1.0, 2.5})
	if !vec.Valid || len(vec.Slice()) != 2 {
		t.Fatalf("unexpected PgVector: %+v", vec)
	}
	if v, err := vec.Value(); err != nil || v == nil {
		t.Fatalf("Value: %v %v", v, err)
	}
	var scanned PgVector
	if err := scanned.Scan("[1,2.5]"); err != nil || !scanned.Valid || len(scanned.Slice()) != 2 {
		t.Fatalf("Scan vector: %+v %v", scanned, err)
	}
	if err := scanned.Scan(nil); err != nil || scanned.Valid {
		t.Fatalf("Scan nil: %+v %v", scanned, err)
	}
	if err := scanned.Scan("not-a-vector"); err == nil {
		t.Fatalf("expected error on invalid vector")
	}
	if scanned.GormDataType() != "vector" {
		t.Fatalf("GormDataType = %s", scanned.GormDataType())
	}
}
