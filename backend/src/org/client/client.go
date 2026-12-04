package feishu

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// FeishuError 飞书外部传输或响应协议异常。
type FeishuError struct {
	Code    string
	Message string
}

func (e *FeishuError) Error() string {
	if e.Message != "" {
		return e.Code + ": " + e.Message
	}
	return e.Code
}

// UserIdentity 通过飞书 OAuth code 换取的脱敏用户身份信息。
type UserIdentity struct {
	UnionID    string
	OpenID     string
	Name       string
	Email      string
	AvatarURL  string
	EmployeeNo string
	JobTitle   string
}

// Department 飞书通讯录部门节点。
type Department struct {
	DepartmentID       string
	ParentDepartmentID string
	Name               string
	Order              int
}

// OrgUser 飞书通讯录成员节点。
type OrgUser struct {
	UnionID       string
	OpenID        string
	Name          string
	Email         string
	EmployeeNo    string
	AvatarURL     string
	JobTitle      string
	DepartmentIDs []string
	StatusActive  bool
}

// Client 飞书开放平台 HTTP 客户端（支持 app_access_token 内存缓存与分页拉取）。
type Client struct {
	appID       string
	appSecret   string
	redirectURI string
	baseURL     string
	httpClient  *http.Client

	mu          sync.Mutex
	cachedToken string
	tokenExpiry time.Time
}

// NewClient 创建飞书客户端。
func NewClient(appID, appSecret, redirectURI, baseURL string) *Client {
	trimmedBase := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if trimmedBase == "" {
		trimmedBase = "https://open.feishu.cn"
	}
	return &Client{
		appID:       strings.TrimSpace(appID),
		appSecret:   strings.TrimSpace(appSecret),
		redirectURI: strings.TrimSpace(redirectURI),
		baseURL:     trimmedBase,
		httpClient:  &http.Client{Timeout: 15 * time.Second},
	}
}

// BuildAuthorizeURL 构造飞书 OAuth 授权跳转 URL。
func (c *Client) BuildAuthorizeURL(state string) string {
	params := url.Values{}
	params.Set("app_id", c.appID)
	params.Set("redirect_uri", c.redirectURI)
	params.Set("state", state)
	return fmt.Sprintf("%s/open-apis/authen/v1/authorize?%s", c.baseURL, params.Encode())
}

// GetAppAccessToken 获取并缓存 tenant/app access token（提前 60 秒刷新）。
func (c *Client) GetAppAccessToken(ctx context.Context) (string, error) {
	c.mu.Lock()
	if c.cachedToken != "" && time.Now().Add(60*time.Second).Before(c.tokenExpiry) {
		tok := c.cachedToken
		c.mu.Unlock()
		return tok, nil
	}
	c.mu.Unlock()

	body, _ := json.Marshal(map[string]string{
		"app_id":     c.appID,
		"app_secret": c.appSecret,
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+"/open-apis/auth/v3/app_access_token/internal", bytes.NewReader(body))
	if err != nil {
		return "", &FeishuError{Code: "feishu_request_failed", Message: err.Error()}
	}
	req.Header.Set("Content-Type", "application/json; charset=utf-8")

	var resp struct {
		Code           int    `json:"code"`
		Msg            string `json:"msg"`
		AppAccessToken string `json:"app_access_token"`
		Expire         int    `json:"expire"`
	}
	if err := c.doJSON(req, &resp); err != nil {
		return "", err
	}
	if resp.Code != 0 || resp.AppAccessToken == "" {
		return "", &FeishuError{Code: "feishu_token_failed", Message: resp.Msg}
	}

	expire := resp.Expire
	if expire <= 0 {
		expire = 7200
	}
	c.mu.Lock()
	c.cachedToken = resp.AppAccessToken
	c.tokenExpiry = time.Now().Add(time.Duration(expire) * time.Second)
	c.mu.Unlock()
	return resp.AppAccessToken, nil
}

// ExchangeCodeForUser 使用授权码换取飞书用户身份。
func (c *Client) ExchangeCodeForUser(ctx context.Context, code string) (*UserIdentity, error) {
	appToken, err := c.GetAppAccessToken(ctx)
	if err != nil {
		return nil, err
	}
	body, _ := json.Marshal(map[string]string{
		"grant_type": "authorization_code",
		"code":       code,
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+"/open-apis/authen/v1/oidc/access_token", bytes.NewReader(body))
	if err != nil {
		return nil, &FeishuError{Code: "feishu_auth_failed", Message: err.Error()}
	}
	req.Header.Set("Authorization", "Bearer "+appToken)
	req.Header.Set("Content-Type", "application/json; charset=utf-8")

	var tokenResp struct {
		Code int    `json:"code"`
		Msg  string `json:"msg"`
		Data struct {
			AccessToken string `json:"access_token"`
		} `json:"data"`
	}
	if err := c.doJSON(req, &tokenResp); err != nil {
		return nil, err
	}
	if tokenResp.Code != 0 || tokenResp.Data.AccessToken == "" {
		return nil, &FeishuError{Code: "feishu_auth_failed", Message: tokenResp.Msg}
	}

	infoReq, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+"/open-apis/authen/v1/user_info", nil)
	if err != nil {
		return nil, &FeishuError{Code: "feishu_auth_failed", Message: err.Error()}
	}
	infoReq.Header.Set("Authorization", "Bearer "+tokenResp.Data.AccessToken)

	var infoResp struct {
		Code int    `json:"code"`
		Msg  string `json:"msg"`
		Data struct {
			UnionID    string `json:"union_id"`
			OpenID     string `json:"open_id"`
			Name       string `json:"name"`
			Email      string `json:"email"`
			AvatarURL  string `json:"avatar_url"`
			EmployeeNo string `json:"employee_no"`
			JobTitle   string `json:"job_title"`
		} `json:"data"`
	}
	if err := c.doJSON(infoReq, &infoResp); err != nil {
		return nil, err
	}
	if infoResp.Code != 0 {
		return nil, &FeishuError{Code: "feishu_auth_failed", Message: infoResp.Msg}
	}
	return &UserIdentity{
		UnionID:    strings.TrimSpace(infoResp.Data.UnionID),
		OpenID:     strings.TrimSpace(infoResp.Data.OpenID),
		Name:       strings.TrimSpace(infoResp.Data.Name),
		Email:      strings.TrimSpace(infoResp.Data.Email),
		AvatarURL:  strings.TrimSpace(infoResp.Data.AvatarURL),
		EmployeeNo: strings.TrimSpace(infoResp.Data.EmployeeNo),
		JobTitle:   strings.TrimSpace(infoResp.Data.JobTitle),
	}, nil
}

// ListAllDepartments 分页拉取飞书全部子部门列表。
func (c *Client) ListAllDepartments(ctx context.Context) ([]Department, error) {
	appToken, err := c.GetAppAccessToken(ctx)
	if err != nil {
		return nil, err
	}
	var out []Department
	pageToken := ""
	for {
		u := fmt.Sprintf("%s/open-apis/contact/v3/departments/0/children?department_id_type=open_department_id&fetch_child=true&page_size=50", c.baseURL)
		if pageToken != "" {
			u += "&page_token=" + url.QueryEscape(pageToken)
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			return nil, &FeishuError{Code: "feishu_sync_failed", Message: err.Error()}
		}
		req.Header.Set("Authorization", "Bearer "+appToken)

		var resp struct {
			Code int    `json:"code"`
			Msg  string `json:"msg"`
			Data struct {
				HasMore   bool   `json:"has_more"`
				PageToken string `json:"page_token"`
				Items     []struct {
					OpenDepartmentID   string `json:"open_department_id"`
					ParentDepartmentID string `json:"parent_department_id"`
					Name               string `json:"name"`
					Order              string `json:"order"`
				} `json:"items"`
			} `json:"data"`
		}
		if err := c.doJSON(req, &resp); err != nil {
			return nil, err
		}
		if resp.Code != 0 {
			return nil, &FeishuError{Code: "feishu_sync_failed", Message: resp.Msg}
		}
		for _, item := range resp.Data.Items {
			var order int
			_, _ = fmt.Sscanf(item.Order, "%d", &order)
			parent := strings.TrimSpace(item.ParentDepartmentID)
			if parent == "0" {
				parent = ""
			}
			out = append(out, Department{
				DepartmentID:       strings.TrimSpace(item.OpenDepartmentID),
				ParentDepartmentID: parent,
				Name:               strings.TrimSpace(item.Name),
				Order:              order,
			})
		}
		if !resp.Data.HasMore || resp.Data.PageToken == "" {
			break
		}
		pageToken = resp.Data.PageToken
	}
	return out, nil
}

// ListAllUsers 分页拉取飞书全部通讯录成员。
func (c *Client) ListAllUsers(ctx context.Context) ([]OrgUser, error) {
	appToken, err := c.GetAppAccessToken(ctx)
	if err != nil {
		return nil, err
	}
	var out []OrgUser
	pageToken := ""
	for {
		u := fmt.Sprintf("%s/open-apis/contact/v3/users/find_by_department?department_id=0&department_id_type=open_department_id&page_size=50", c.baseURL)
		if pageToken != "" {
			u += "&page_token=" + url.QueryEscape(pageToken)
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			return nil, &FeishuError{Code: "feishu_sync_failed", Message: err.Error()}
		}
		req.Header.Set("Authorization", "Bearer "+appToken)

		var resp struct {
			Code int    `json:"code"`
			Msg  string `json:"msg"`
			Data struct {
				HasMore   bool   `json:"has_more"`
				PageToken string `json:"page_token"`
				Items     []struct {
					UnionID       string   `json:"union_id"`
					OpenID        string   `json:"open_id"`
					Name          string   `json:"name"`
					Email         string   `json:"email"`
					EmployeeNo    string   `json:"employee_no"`
					JobTitle      string   `json:"job_title"`
					DepartmentIDs []string `json:"department_ids"`
					Avatar        struct {
						Avatar240 string `json:"avatar_240"`
					} `json:"avatar"`
					Status struct {
						IsActivated bool `json:"is_activated"`
						IsFrozen    bool `json:"is_frozen"`
						IsResigned  bool `json:"is_resigned"`
					} `json:"status"`
				} `json:"items"`
			} `json:"data"`
		}
		if err := c.doJSON(req, &resp); err != nil {
			return nil, err
		}
		if resp.Code != 0 {
			return nil, &FeishuError{Code: "feishu_sync_failed", Message: resp.Msg}
		}
		for _, item := range resp.Data.Items {
			active := item.Status.IsActivated && !item.Status.IsFrozen && !item.Status.IsResigned
			out = append(out, OrgUser{
				UnionID:       strings.TrimSpace(item.UnionID),
				OpenID:        strings.TrimSpace(item.OpenID),
				Name:          strings.TrimSpace(item.Name),
				Email:         strings.TrimSpace(item.Email),
				EmployeeNo:    strings.TrimSpace(item.EmployeeNo),
				AvatarURL:     strings.TrimSpace(item.Avatar.Avatar240),
				JobTitle:      strings.TrimSpace(item.JobTitle),
				DepartmentIDs: item.DepartmentIDs,
				StatusActive:  active,
			})
		}
		if !resp.Data.HasMore || resp.Data.PageToken == "" {
			break
		}
		pageToken = resp.Data.PageToken
	}
	return out, nil
}

func (c *Client) doJSON(req *http.Request, dst any) error {
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return &FeishuError{Code: "feishu_request_failed", Message: err.Error()}
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 8*1024*1024))
	if err != nil {
		return &FeishuError{Code: "feishu_read_failed", Message: err.Error()}
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return &FeishuError{Code: "feishu_http_error", Message: fmt.Sprintf("status=%d", resp.StatusCode)}
	}
	if err := json.Unmarshal(body, dst); err != nil {
		return &FeishuError{Code: "feishu_decode_failed", Message: err.Error()}
	}
	return nil
}
