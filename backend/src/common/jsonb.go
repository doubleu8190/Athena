package common

import (
	"database/sql/driver"
	"encoding/json"
	"errors"
)

// JSONMap 映射 PostgreSQL JSONB 对象列。
type JSONMap map[string]any

// Value 实现 driver.Valuer。
func (m JSONMap) Value() (driver.Value, error) {
	if m == nil {
		return "{}", nil
	}
	b, err := json.Marshal(m)
	if err != nil {
		return nil, err
	}
	return string(b), nil
}

// Scan 实现 sql.Scanner。
func (m *JSONMap) Scan(value any) error {
	if value == nil {
		*m = nil
		return nil
	}
	var bytes []byte
	switch v := value.(type) {
	case []byte:
		bytes = v
	case string:
		bytes = []byte(v)
	default:
		return errors.New("unsupported JSONMap scan type")
	}
	var out map[string]any
	if err := json.Unmarshal(bytes, &out); err != nil {
		return err
	}
	*m = out
	return nil
}

// JSONRaw 映射任意 JSONB 值（数组、对象或标量）。
type JSONRaw json.RawMessage

// Value 实现 driver.Valuer。
func (r JSONRaw) Value() (driver.Value, error) {
	if len(r) == 0 {
		return "null", nil
	}
	return string(r), nil
}

// Scan 实现 sql.Scanner。
func (r *JSONRaw) Scan(value any) error {
	if value == nil {
		*r = nil
		return nil
	}
	switch v := value.(type) {
	case []byte:
		copied := make([]byte, len(v))
		copy(copied, v)
		*r = copied
	case string:
		*r = []byte(v)
	default:
		return errors.New("unsupported JSONRaw scan type")
	}
	return nil
}
