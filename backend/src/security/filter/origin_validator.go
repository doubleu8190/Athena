package filter

import (
	"net/url"
	"strings"
)

var safeMethods = map[string]bool{
	"GET":     true,
	"HEAD":    true,
	"OPTIONS": true,
}

// NormalizeOrigin 把 http(s) origin 规范化为小写 scheme、host 和可选端口；非法格式返回空字符串。
func NormalizeOrigin(value string) string {
	trimmed := strings.TrimSpace(value)
	if trimmed == "" {
		return ""
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return ""
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return ""
	}
	host := u.Hostname()
	if host == "" {
		return ""
	}
	if u.Path != "" && u.Path != "/" {
		return ""
	}
	if u.RawQuery != "" || u.Fragment != "" || u.User != nil {
		return ""
	}
	lowerHost := strings.ToLower(host)
	if strings.Contains(lowerHost, ":") && !strings.HasPrefix(lowerHost, "[") {
		lowerHost = "[" + lowerHost + "]"
	}
	port := u.Port()
	defaultPort := "80"
	if scheme == "https" {
		defaultPort = "443"
	}
	netloc := lowerHost
	if port != "" && port != defaultPort {
		netloc = lowerHost + ":" + port
	}
	return scheme + "://" + netloc
}

// IsOriginAllowed 判断写请求 Origin 是否与请求自身源或配置的 publicOrigin 同源。
func IsOriginAllowed(method, suppliedOrigin, requestOrigin, configuredPublicOrigin string) bool {
	if safeMethods[strings.ToUpper(method)] {
		return true
	}
	if suppliedOrigin == "" {
		return true
	}
	allowed := map[string]bool{}
	if normReq := NormalizeOrigin(requestOrigin); normReq != "" {
		allowed[normReq] = true
	}
	if normPub := NormalizeOrigin(configuredPublicOrigin); normPub != "" {
		allowed[normPub] = true
	}
	submitted := NormalizeOrigin(suppliedOrigin)
	return submitted != "" && allowed[submitted]
}
