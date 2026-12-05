package client

import (
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	"athena-golang/src/config"
)

type fcFinalRT func(*http.Request) (*http.Response, error)

func (f fcFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestFeishuClientFinalBranches(t *testing.T) {
	// Disabled client errors
	dis := NewFeishuClient(config.FeishuProperties{Enabled: false})
	if _, err := dis.ExchangeCodeForUser("c"); err == nil {
		t.Fatal("expected feishu_not_enabled")
	}
	if _, err := dis.ListDepartments(); err == nil {
		t.Fatal("expected feishu_not_enabled")
	}
	if _, err := dis.ListDepartmentUsers("d1"); err == nil {
		t.Fatal("expected feishu_not_enabled")
	}

	// Enabled client error paths
	c := NewFeishuClient(config.FeishuProperties{Enabled: true, AppID: "id1", AppSecret: "s1", RedirectURI: "https://a/cb"})
	if _, err := c.ExchangeCodeForUser("   "); err == nil {
		t.Fatal("expected error on blank code")
	}
	if _, err := c.ListDepartmentUsers("   "); err == nil {
		t.Fatal("expected error on blank dept id")
	}

	// Token expired code 99991663 -> forces refresh & retries -> succeeds with pagination loop detection
	calls := 0
	c.httpClient = &http.Client{Transport: fcFinalRT(func(r *http.Request) (*http.Response, error) {
		p := r.URL.Path
		h := http.Header{"Content-Type": []string{"application/json"}}
		if strings.Contains(p, "tenant_access_token") {
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"tenant_access_token":"tok1","expire":7200}`))}, nil
		}
		if strings.Contains(p, "departments/0/children") {
			calls++
			if calls == 1 {
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":99991663}`))}, nil
			}
			// Cursor loop (has_more=true with empty page_token)
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"has_more":true,"page_token":"","items":[]}}`))}, nil
		}
		if strings.Contains(p, "find_by_department") {
			// Paginated users: page 1 -> page 2 -> done
			if r.URL.Query().Get("page_token") == "" {
				return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"has_more":true,"page_token":"p2","items":[{"union_id":"u1","name":"A"}]}}`))}, nil
			}
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"has_more":false,"items":[{"open_id":"o2","en_name":"B"}]}}`))}, nil
		}
		if strings.Contains(p, "oidc/access_token") {
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"access_token":"utok"}}`))}, nil
		}
		if strings.Contains(p, "user_info") {
			// Missing both union_id and open_id -> error
			return &http.Response{StatusCode: 200, Header: h, Body: io.NopCloser(strings.NewReader(`{"code":0,"data":{"name":"NoID"}}`))}, nil
		}
		return &http.Response{StatusCode: 500, Header: h, Body: io.NopCloser(strings.NewReader("err"))}, nil
	})}

	if _, err := c.ListDepartments(); err == nil {
		t.Fatal("expected cursor loop error on ListDepartments")
	}
	emps, err := c.ListDepartmentUsers("d1")
	if err != nil || len(emps) != 2 {
		t.Fatalf("paginated ListDepartmentUsers failed: %+v %v", emps, err)
	}
	if _, err := c.ExchangeCodeForUser("code1"); err == nil {
		t.Fatal("expected error when user_info lacks union_id and open_id")
	}

	// Non-zero code & HTTP 500 & invalid JSON & transport error in doJSON
	for _, tc := range []struct {
		err    error
		status int
		body   string
	}{
		{errors.New("net"), 0, ""},
		{nil, 500, "err"},
		{nil, 200, "bad-json"},
		{nil, 200, `{"code":12345}`},
	} {
		c.cached = nil
		c.httpClient = &http.Client{Transport: fcFinalRT(func(r *http.Request) (*http.Response, error) {
			if strings.Contains(r.URL.Path, "tenant_access_token") {
				return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(`{"code":0,"tenant_access_token":"t","expire":3600}`))}, nil
			}
			if tc.err != nil {
				return nil, tc.err
			}
			return &http.Response{StatusCode: tc.status, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		if _, err := c.ListDepartmentUsers("d1"); err == nil {
			t.Fatalf("expected error for %+v", tc)
		}
	}

	if firstClip(map[string]any{}, 10, "a", "b") != "" {
		t.Fatal("expected empty firstClip")
	}
}
