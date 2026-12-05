package client

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"athena-golang/src/config"
	orgmodel "athena-golang/src/org/model"
	"athena-golang/src/web"
)

const (
	DefaultFeishuBaseURL = "https://open.feishu.cn"
	feishuPageSize       = 50
	feishuMaxPages       = 1000
)

var feishuTokenExpiredCodes = map[int]bool{
	99991663: true,
	99991664: true,
	99991668: true,
}

type cachedToken struct {
	value     string
	expiresAt time.Time
}

// FeishuClient 飞书开放平台原生 SSO 与通讯录 REST 客户端。
type FeishuClient struct {
	props      config.FeishuProperties
	baseURL    string
	httpClient *http.Client
	mu         sync.Mutex
	cached     *cachedToken
}

func NewFeishuClient(props config.FeishuProperties) *FeishuClient {
	base := strings.TrimRight(strings.TrimSpace(props.BaseURL), "/")
	if base == "" {
		base = DefaultFeishuBaseURL
	}
	return &FeishuClient{
		props:      props,
		baseURL:    base,
		httpClient: config.NewDefaultHTTPClient(15 * time.Second),
	}
}

func (c *FeishuClient) IsEnabled() bool {
	return c.props.Enabled
}

func (c *FeishuClient) BuildAuthorizeURL(state string) (string, error) {
	if !c.props.Enabled {
		return "", web.ErrConflict("feishu_not_enabled")
	}
	if strings.TrimSpace(state) == "" {
		return "", web.ErrBadRequest("invalid_oauth_state")
	}
	return fmt.Sprintf("%s/open-apis/authen/v1/authorize?app_id=%s&redirect_uri=%s&state=%s",
		c.baseURL,
		url.QueryEscape(c.props.AppID),
		url.QueryEscape(c.props.RedirectURI),
		url.QueryEscape(state),
	), nil
}

func (c *FeishuClient) GetTenantAccessToken(forceRefresh bool) (string, error) {
	if !c.props.Enabled {
		return "", web.ErrConflict("feishu_not_enabled")
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := config.NowUTC()
	if !forceRefresh && c.cached != nil && now.Before(c.cached.expiresAt) {
		return c.cached.value, nil
	}
	payload, err := c.doJSON(http.MethodPost, "/open-apis/auth/v3/tenant_access_token/internal", "", map[string]any{
		"app_id":     c.props.AppID,
		"app_secret": c.props.AppSecret,
	})
	if err != nil {
		return "", web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	data, _ := payload["data"].(map[string]any)
	token := asString(payload["tenant_access_token"])
	if token == "" && data != nil {
		token = asString(data["tenant_access_token"])
	}
	expireSec := asFloat(payload["expire"])
	if expireSec <= 0 && data != nil {
		expireSec = asFloat(data["expire"])
	}
	if token == "" || expireSec <= 0 {
		return "", web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	ttl := time.Duration(expireSec * float64(time.Second))
	lead := min(5*time.Minute, ttl/4)
	effective := max(time.Second, ttl-lead)
	c.cached = &cachedToken{value: token, expiresAt: now.Add(effective)}
	return token, nil
}

func (c *FeishuClient) ExchangeCodeForUser(code string) (*orgmodel.FeishuUserIdentity, error) {
	if !c.props.Enabled {
		return nil, web.ErrConflict("feishu_not_enabled")
	}
	trimmed := strings.TrimSpace(code)
	if trimmed == "" || len(trimmed) > 512 {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	oidcResp, err := c.doTenantJSON(http.MethodPost, "/open-apis/authen/v1/oidc/access_token", map[string]any{
		"grant_type": "authorization_code",
		"code":       trimmed,
	})
	if err != nil {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	oidcData, _ := oidcResp["data"].(map[string]any)
	userToken := ""
	if oidcData != nil {
		userToken = asString(oidcData["access_token"])
	}
	if userToken == "" {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	userResp, err := c.doJSON(http.MethodGet, "/open-apis/authen/v1/user_info", userToken, nil)
	if err != nil {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	userData, _ := userResp["data"].(map[string]any)
	if userData == nil || asFloat(userResp["code"]) != 0 {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	unionID := clipString(asString(userData["union_id"]), 128)
	openID := clipString(asString(userData["open_id"]), 128)
	if unionID == "" && openID == "" {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_auth_failed")
	}
	return &orgmodel.FeishuUserIdentity{
		UnionID:    unionID,
		OpenID:     openID,
		Name:       firstClip(userData, 80, "name", "en_name"),
		Email:      firstClip(userData, 320, "enterprise_email", "email"),
		AvatarURL:  firstClip(userData, 1024, "avatar_url", "avatar_middle", "avatar_thumb"),
		EmployeeNo: clipString(asString(userData["employee_no"]), 64),
		JobTitle:   clipString(asString(userData["job_title"]), 120),
	}, nil
}

func (c *FeishuClient) ListDepartments() ([]orgmodel.RemoteDepartment, error) {
	if !c.props.Enabled {
		return nil, web.ErrConflict("feishu_not_enabled")
	}
	var results []orgmodel.RemoteDepartment
	pageToken := ""
	seen := map[string]bool{}
	for page := 0; page < feishuMaxPages; page++ {
		q := url.Values{}
		q.Set("department_id_type", "open_department_id")
		q.Set("fetch_child", "true")
		q.Set("page_size", strconv.Itoa(feishuPageSize))
		if pageToken != "" {
			q.Set("page_token", pageToken)
		}
		resp, err := c.doTenantJSON(http.MethodGet, "/open-apis/contact/v3/departments/0/children?"+q.Encode(), nil)
		if err != nil {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		data, _ := resp["data"].(map[string]any)
		if data == nil {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		if items, ok := data["items"].([]any); ok {
			for _, raw := range items {
				if m, ok := raw.(map[string]any); ok {
					results = append(results, parseRemoteDepartment(m))
				}
			}
		}
		hasMore, _ := data["has_more"].(bool)
		nextToken := clipString(asString(data["page_token"]), 512)
		if !hasMore {
			return results, nil
		}
		if nextToken == "" || seen[nextToken] {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		seen[nextToken] = true
		pageToken = nextToken
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
}

func (c *FeishuClient) ListDepartmentUsers(departmentExternalID string) ([]orgmodel.RemoteEmployee, error) {
	if !c.props.Enabled {
		return nil, web.ErrConflict("feishu_not_enabled")
	}
	if strings.TrimSpace(departmentExternalID) == "" {
		return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
	}
	var results []orgmodel.RemoteEmployee
	pageToken := ""
	seen := map[string]bool{}
	for page := 0; page < feishuMaxPages; page++ {
		q := url.Values{}
		q.Set("department_id_type", "open_department_id")
		q.Set("department_id", departmentExternalID)
		q.Set("page_size", strconv.Itoa(feishuPageSize))
		if pageToken != "" {
			q.Set("page_token", pageToken)
		}
		resp, err := c.doTenantJSON(http.MethodGet, "/open-apis/contact/v3/users/find_by_department?"+q.Encode(), nil)
		if err != nil {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		data, _ := resp["data"].(map[string]any)
		if data == nil {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		if items, ok := data["items"].([]any); ok {
			for _, raw := range items {
				if m, ok := raw.(map[string]any); ok {
					results = append(results, parseRemoteEmployee(m, departmentExternalID))
				}
			}
		}
		hasMore, _ := data["has_more"].(bool)
		nextToken := clipString(asString(data["page_token"]), 512)
		if !hasMore {
			return results, nil
		}
		if nextToken == "" || seen[nextToken] {
			return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
		}
		seen[nextToken] = true
		pageToken = nextToken
	}
	return nil, web.NewDomainError(http.StatusBadGateway, "feishu_upstream_error")
}

func (c *FeishuClient) doTenantJSON(method, path string, body any) (map[string]any, error) {
	token, err := c.GetTenantAccessToken(false)
	if err != nil {
		return nil, err
	}
	resp, err := c.doJSON(method, path, token, body)
	if err == nil {
		if code := int(asFloat(resp["code"])); feishuTokenExpiredCodes[code] {
			token, err = c.GetTenantAccessToken(true)
			if err != nil {
				return nil, err
			}
			resp, err = c.doJSON(method, path, token, body)
		}
	}
	if err != nil {
		return nil, err
	}
	if code := int(asFloat(resp["code"])); code != 0 {
		return nil, fmt.Errorf("feishu code=%d", code)
	}
	return resp, nil
}

func (c *FeishuClient) doJSON(method, path, bearer string, body any) (map[string]any, error) {
	var bodyReader io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		bodyReader = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, c.baseURL+path, bodyReader)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 10*1024*1024))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("feishu http status=%d", resp.StatusCode)
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func parseRemoteDepartment(m map[string]any) orgmodel.RemoteDepartment {
	extID := asString(m["open_department_id"])
	if extID == "" {
		extID = asString(m["department_id"])
	}
	parentID := asString(m["parent_department_id"])
	orderIdx, _ := strconv.Atoi(asString(m["order"]))
	isDeleted := false
	if status, ok := m["status"].(map[string]any); ok {
		if del, ok := status["is_deleted"].(bool); ok {
			isDeleted = del
		}
	}
	return orgmodel.RemoteDepartment{
		ExternalID:       extID,
		ParentExternalID: parentID,
		Name:             asString(m["name"]),
		OrderIndex:       orderIdx,
		IsDeleted:        isDeleted,
	}
}

func parseRemoteEmployee(m map[string]any, fallbackDepartmentID string) orgmodel.RemoteEmployee {
	var deptIDs []string
	if rawDepts, ok := m["department_ids"].([]any); ok {
		for _, item := range rawDepts {
			if s := clipString(asString(item), 128); s != "" && !slices.Contains(deptIDs, s) {
				deptIDs = append(deptIDs, s)
			}
		}
	}
	if len(deptIDs) == 0 && fallbackDepartmentID != "" && fallbackDepartmentID != "0" {
		deptIDs = append(deptIDs, fallbackDepartmentID)
	}
	avatarURL := ""
	if av, ok := m["avatar"].(map[string]any); ok {
		avatarURL = firstClip(av, 1024, "avatar_origin", "avatar_640", "avatar_240", "avatar_72")
	}
	isActive := true
	if status, ok := m["status"].(map[string]any); ok {
		resigned, _ := status["is_resigned"].(bool)
		frozen, _ := status["is_frozen"].(bool)
		exited, _ := status["is_exited"].(bool)
		activated, hasActivation := status["is_activated"].(bool)
		isActive = !resigned && !frozen && !exited && (!hasActivation || activated)
	}
	return orgmodel.RemoteEmployee{
		UnionID:               clipString(asString(m["union_id"]), 128),
		OpenID:                clipString(asString(m["open_id"]), 128),
		Name:                  firstClip(m, 80, "name", "en_name"),
		Email:                 firstClip(m, 320, "enterprise_email", "email"),
		EmployeeNo:            clipString(asString(m["employee_no"]), 64),
		AvatarURL:             avatarURL,
		JobTitle:              clipString(asString(m["job_title"]), 120),
		DepartmentExternalIDs: deptIDs,
		IsActive:              isActive,
	}
}

func asString(v any) string {
	if v == nil {
		return ""
	}
	switch x := v.(type) {
	case string:
		return strings.TrimSpace(x)
	case float64:
		return strconv.FormatInt(int64(x), 10)
	default:
		return ""
	}
}

func asFloat(v any) float64 {
	if f, ok := v.(float64); ok {
		return f
	}
	return 0
}

func clipString(s string, maxLen int) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	runes := []rune(s)
	if len(runes) > maxLen {
		return string(runes[:maxLen])
	}
	return s
}

func firstClip(m map[string]any, maxLen int, keys ...string) string {
	for _, k := range keys {
		if v := clipString(asString(m[k]), maxLen); v != "" {
			return v
		}
	}
	return ""
}
