package config

import (
	"encoding/json"
	"net"
	"net/http"
	"time"
)

// NewDefaultHTTPClient 对应 HttpClientConfig 中的默认 HTTP 客户端。
func NewDefaultHTTPClient(timeout time.Duration) *http.Client {
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	return &http.Client{
		Timeout: timeout,
		Transport: &http.Transport{
			MaxIdleConns:        100,
			MaxIdleConnsPerHost: 20,
			IdleConnTimeout:     90 * time.Second,
		},
	}
}

// NewStreamingHTTPClient 对应流式 LLM SSE / MCP 客户端（无全局总超时，靠 context 控制；配置建连与 TLS 握手超时）。
func NewStreamingHTTPClient() *http.Client {
	return &http.Client{
		Timeout: 0,
		Transport: &http.Transport{
			DialContext: (&net.Dialer{
				Timeout:   15 * time.Second,
				KeepAlive: 30 * time.Second,
			}).DialContext,
			TLSHandshakeTimeout:   10 * time.Second,
			ExpectContinueTimeout: 1 * time.Second,
			MaxIdleConns:          100,
			MaxIdleConnsPerHost:   20,
			IdleConnTimeout:       90 * time.Second,
		},
	}
}

// NowUTC 对应 TimeConfig，统一使用 UTC 时钟。
func NowUTC() time.Time {
	return time.Now().UTC()
}

// FormatISO 将时间格式化为 RFC3339Nano UTC 字符串（对应 JacksonConfig write-dates-as-timestamps=false）。
func FormatISO(t time.Time) string {
	return t.UTC().Format(time.RFC3339Nano)
}

// FormatISOPtr 可空时间格式化辅助函数。
func FormatISOPtr(t *time.Time) *string {
	if t == nil {
		return nil
	}
	s := FormatISO(*t)
	return &s
}

// MarshalCompactJSON 紧凑序列化 JSON（无额外空格，对应 JacksonConfig.sharedJsonMapper）。
func MarshalCompactJSON(v any) ([]byte, error) {
	return json.Marshal(v)
}
