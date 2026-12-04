package common

import "time"

// NowUTC 返回当前 UTC 时间（截断至微秒以匹配 PostgreSQL TIMESTAMPTZ 精度）。
func NowUTC() time.Time {
	return time.Now().UTC().Truncate(time.Microsecond)
}

// FormatRFC3339 返回标准 UTC RFC3339 时间字符串。
func FormatRFC3339(t time.Time) string {
	return t.UTC().Format(time.RFC3339)
}
