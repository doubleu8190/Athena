package client

import (
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	"athena-golang/src/config"
)

type rtFunc func(*http.Request) (*http.Response, error)

func (f rtFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func jsonResp(status int, body string) *http.Response {
	return &http.Response{
		StatusCode: status,
		Header:     make(http.Header),
		Body:       io.NopCloser(strings.NewReader(body)),
	}
}

func TestFeishuClient(t *testing.T) {
	// Disabled client
	disabled := NewFeishuClient(config.FeishuProperties{Enabled: false})
	if disabled.IsEnabled() {
		t.Fatalf("expected disabled")
	}
	if _, err := disabled.BuildAuthorizeURL("st"); err == nil {
		t.Fatalf("expected error when disabled")
	}
	if _, err := disabled.GetTenantAccessToken(false); err == nil {
		t.Fatalf("expected error when disabled")
	}
	if _, err := disabled.ExchangeCodeForUser("c"); err == nil {
		t.Fatalf("expected error when disabled")
	}
	if _, err := disabled.ListDepartments(); err == nil {
		t.Fatalf("expected error when disabled")
	}
	if _, err := disabled.ListDepartmentUsers("d1"); err == nil {
		t.Fatalf("expected error when disabled")
	}

	// Enabled client with custom RoundTripper
	fc := NewFeishuClient(config.FeishuProperties{
		Enabled:     true,
		AppID:       "app1",
		AppSecret:   strings.Repeat("z", 8),
		RedirectURI: "https://app.local/cb",
		BaseURL:     "https://feishu.local/",
	})
	if !fc.IsEnabled() {
		t.Fatalf("expected enabled")
	}
	if _, err := fc.BuildAuthorizeURL("  "); err == nil {
		t.Fatalf("expected error on empty state")
	}
	u, err := fc.BuildAuthorizeURL("state123")
	if err != nil || !strings.Contains(u, "state=state123") {
		t.Fatalf("BuildAuthorizeURL: %q %v", u, err)
	}

	tokenCalls := 0
	expiredOnce := true
	fc.httpClient = &http.Client{
		Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
			switch {
			case strings.Contains(r.URL.Path, "tenant_access_token"):
				tokenCalls++
				return jsonResp(200, `{"code":0,"tenant_access_token":"tat-1","expire":7200}`), nil
			case strings.Contains(r.URL.Path, "oidc/access_token"):
				if expiredOnce {
					expiredOnce = false
					return jsonResp(200, `{"code":99991663}`), nil
				}
				return jsonResp(200, `{"code":0,"data":{"access_token":"uat-1"}}`), nil
			case strings.Contains(r.URL.Path, "user_info"):
				return jsonResp(200, `{"code":0,"data":{"union_id":"u1","open_id":"o1","name":"Alice","enterprise_email":"a@corp.local","avatar_url":"https://img/1","employee_no":"E1","job_title":"Eng"}}`), nil
			case strings.Contains(r.URL.Path, "/departments/0/children"):
				if r.URL.Query().Get("page_token") == "" {
					return jsonResp(200, `{"code":0,"data":{"has_more":true,"page_token":"p2","items":[{"open_department_id":"od1","parent_department_id":"0","name":"Eng","order":"1","status":{"is_deleted":false}}]}}`), nil
				}
				return jsonResp(200, `{"code":0,"data":{"has_more":false,"items":[{"department_id":"od2","parent_department_id":"od1","name":"QA","order":2,"status":{"is_deleted":true}}]}}`), nil
			case strings.Contains(r.URL.Path, "find_by_department"):
				return jsonResp(200, `{"code":0,"data":{"has_more":false,"items":[{"union_id":"u1","open_id":"o1","name":"Alice","email":"a@corp.local","employee_no":"E1","job_title":"Eng","avatar":{"avatar_origin":"https://img/o"},"status":{"is_resigned":false,"is_frozen":false,"is_exited":false,"is_activated":true},"department_ids":["od1","od1"]}]}}`), nil
			default:
				return jsonResp(404, `{}`), nil
			}
		}),
	}

	// ExchangeCodeForUser (also tests expired token retry)
	if _, err := fc.ExchangeCodeForUser(" "); err == nil {
		t.Fatalf("expected error on empty code")
	}
	id, err := fc.ExchangeCodeForUser("code-ok")
	if err != nil || id.UnionID != "u1" || id.Email != "a@corp.local" || tokenCalls != 2 {
		t.Fatalf("ExchangeCodeForUser unexpected: %+v err=%v tokenCalls=%d", id, err, tokenCalls)
	}

	// Cached token reuse
	tok, err := fc.GetTenantAccessToken(false)
	if err != nil || tok != "tat-1" || tokenCalls != 2 {
		t.Fatalf("expected cached token reuse: %q %v %d", tok, err, tokenCalls)
	}

	// ListDepartments (multi-page)
	depts, err := fc.ListDepartments()
	if err != nil || len(depts) != 2 || depts[0].ExternalID != "od1" || !depts[1].IsDeleted {
		t.Fatalf("ListDepartments unexpected: %+v %v", depts, err)
	}

	// ListDepartmentUsers
	if _, err := fc.ListDepartmentUsers(" "); err == nil {
		t.Fatalf("expected error on empty dept id")
	}
	emps, err := fc.ListDepartmentUsers("od1")
	if err != nil || len(emps) != 1 || len(emps[0].DepartmentExternalIDs) != 1 || !emps[0].IsActive {
		t.Fatalf("ListDepartmentUsers unexpected: %+v %v", emps, err)
	}

	// Error paths: network error, non-2xx, bad json
	fc.httpClient = &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		return nil, errors.New("net err")
	})}
	if _, err := fc.GetTenantAccessToken(true); err == nil {
		t.Fatalf("expected error on network failure")
	}
	fc.httpClient = &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		return jsonResp(500, "err"), nil
	})}
	if _, err := fc.GetTenantAccessToken(true); err == nil {
		t.Fatalf("expected error on HTTP 500")
	}
	fc.httpClient = &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		return jsonResp(200, `{"code":0,"data":{"tenant_access_token":"","expire":0}}`), nil
	})}
	if _, err := fc.GetTenantAccessToken(true); err == nil {
		t.Fatalf("expected error on empty token")
	}

	// Helpers
	if asString(nil) != "" || asString(float64(42)) != "42" || asString(true) != "" {
		t.Fatalf("asString unexpected")
	}
	if clipString("你好世界", 2) != "你好" || clipString("   ", 5) != "" {
		t.Fatalf("clipString unexpected")
	}
}
