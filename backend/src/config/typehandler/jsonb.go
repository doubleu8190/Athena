package typehandler

import (
	"database/sql/driver"
	"encoding/json"
	"errors"
	"fmt"
)

// JSONRaw 通用 PostgreSQL jsonb 原始字节类型，对应 JsonNodeTypeHandler / JsonbTypeHandler。
type JSONRaw []byte

func (j JSONRaw) Value() (driver.Value, error) {
	if len(j) == 0 {
		return nil, nil
	}
	return string(j), nil
}

func (j *JSONRaw) Scan(value any) error {
	if value == nil {
		*j = nil
		return nil
	}
	switch v := value.(type) {
	case []byte:
		cp := make([]byte, len(v))
		copy(cp, v)
		*j = cp
		return nil
	case string:
		*j = []byte(v)
		return nil
	default:
		return fmt.Errorf("typehandler: unsupported JSONRaw scan type %T", value)
	}
}

func (j JSONRaw) MarshalJSON() ([]byte, error) {
	if len(j) == 0 {
		return []byte("null"), nil
	}
	return j, nil
}

func (j *JSONRaw) UnmarshalJSON(data []byte) error {
	if j == nil {
		return errors.New("typehandler: UnmarshalJSON on nil JSONRaw")
	}
	*j = append((*j)[0:0], data...)
	return nil
}

func (JSONRaw) GormDataType() string { return "jsonb" }

// JSONMap 对应 JsonbMapTypeHandler（PostgreSQL jsonb -> map[string]any）。
type JSONMap map[string]any

func (m JSONMap) Value() (driver.Value, error) {
	if m == nil {
		return nil, nil
	}
	b, err := json.Marshal(m)
	if err != nil {
		return nil, err
	}
	return string(b), nil
}

func (m *JSONMap) Scan(value any) error {
	if value == nil {
		*m = nil
		return nil
	}
	var raw []byte
	switch v := value.(type) {
	case []byte:
		raw = v
	case string:
		raw = []byte(v)
	default:
		return fmt.Errorf("typehandler: unsupported JSONMap scan type %T", value)
	}
	if len(raw) == 0 {
		*m = nil
		return nil
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		return err
	}
	*m = out
	return nil
}

func (JSONMap) GormDataType() string { return "jsonb" }

// JSONList 对应 JsonbListTypeHandler（PostgreSQL jsonb -> []any）。
type JSONList []any

func (l JSONList) Value() (driver.Value, error) {
	if l == nil {
		return nil, nil
	}
	b, err := json.Marshal(l)
	if err != nil {
		return nil, err
	}
	return string(b), nil
}

func (l *JSONList) Scan(value any) error {
	if value == nil {
		*l = nil
		return nil
	}
	var raw []byte
	switch v := value.(type) {
	case []byte:
		raw = v
	case string:
		raw = []byte(v)
	default:
		return fmt.Errorf("typehandler: unsupported JSONList scan type %T", value)
	}
	if len(raw) == 0 {
		*l = nil
		return nil
	}
	var out []any
	if err := json.Unmarshal(raw, &out); err != nil {
		return err
	}
	*l = out
	return nil
}

func (JSONList) GormDataType() string { return "jsonb" }

// StringList 对应 StringListJsonbTypeHandler（PostgreSQL jsonb -> []string）。
type StringList []string

func (s StringList) Value() (driver.Value, error) {
	if s == nil {
		return nil, nil
	}
	b, err := json.Marshal(s)
	if err != nil {
		return nil, err
	}
	return string(b), nil
}

func (s *StringList) Scan(value any) error {
	if value == nil {
		*s = nil
		return nil
	}
	var raw []byte
	switch v := value.(type) {
	case []byte:
		raw = v
	case string:
		raw = []byte(v)
	default:
		return fmt.Errorf("typehandler: unsupported StringList scan type %T", value)
	}
	if len(raw) == 0 {
		*s = nil
		return nil
	}
	var out []string
	if err := json.Unmarshal(raw, &out); err != nil {
		return err
	}
	*s = out
	return nil
}

func (StringList) GormDataType() string { return "jsonb" }
