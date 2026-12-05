package model

import (
	"encoding/json"
	"math"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"

	"athena-golang/src/llm/entity"
	"athena-golang/src/security/crypto"
	"athena-golang/src/web"
)

const (
	MaxContextWindowTokens    = 1048576
	MaxOutputTokens           = 1000000
	MaxScenarioLabelLength    = 64
	MaxScenarioDescriptionLen = 255
	DefaultTriggerTokens      = int64(48000)
	DefaultRecentRatio        = 0.25
	DefaultRecentTokenCap     = int64(20000)
	DefaultSummaryRatio       = 0.08
	DefaultSummaryTokenCap    = int64(4000)
	MaxCompressionTokenBudget = int64(2000000)
)

var validTokenizerEncodings = map[string]bool{
	"cl100k_base": true,
	"o200k_base":  true,
}

var patchAllowedFields = map[string]bool{
	"expected_version": true, "name": true, "base_url": true, "model": true, "api_key": true,
	"context_window_tokens": true, "tokenizer_encoding": true, "supports_stream": true,
	"supports_tools": true, "supports_parallel_tool_calls": true, "max_output_tokens": true,
	"request_timeout_seconds": true, "execution_timeout_seconds": true, "max_concurrency": true,
	"temperature": true, "enabled": true, "visible_to_users": true,
	"scenario_label": true, "scenario_description": true, "supports_vision": true,
}

var patchNullableFields = map[string]bool{
	"expected_version": true, "api_key": true, "temperature": true,
	"scenario_label": true, "scenario_description": true,
}

type ModelProfileCreateRequest struct {
	Name                      string   `json:"name"`
	BaseURL                   string   `json:"base_url"`
	Model                     string   `json:"model"`
	APIKey                    string   `json:"api_key"`
	ContextWindowTokens       *int     `json:"context_window_tokens"`
	TokenizerEncoding         *string  `json:"tokenizer_encoding"`
	SupportsStream            *bool    `json:"supports_stream"`
	SupportsTools             *bool    `json:"supports_tools"`
	SupportsParallelToolCalls *bool    `json:"supports_parallel_tool_calls"`
	MaxOutputTokens           *int     `json:"max_output_tokens"`
	RequestTimeoutSeconds     *int     `json:"request_timeout_seconds"`
	ExecutionTimeoutSeconds   *int     `json:"execution_timeout_seconds"`
	MaxConcurrency            *int     `json:"max_concurrency"`
	Temperature               *float64 `json:"temperature"`
	VisibleToUsers            *bool    `json:"visible_to_users"`
	ScenarioLabel             *string  `json:"scenario_label"`
	ScenarioDescription       *string  `json:"scenario_description"`
	SupportsVision            *bool    `json:"supports_vision"`
}

type ModelProfileUpdatePatch struct {
	ExpectedVersion           *int
	HasName                   bool
	Name                      string
	HasBaseURL                bool
	BaseURL                   string
	HasModel                  bool
	Model                     string
	HasAPIKey                 bool
	APIKey                    *string
	HasContextWindowTokens    bool
	ContextWindowTokens       int
	HasTokenizerEncoding      bool
	TokenizerEncoding         string
	HasSupportsStream         bool
	SupportsStream            bool
	HasSupportsTools          bool
	SupportsTools             bool
	HasSupportsParallelTools  bool
	SupportsParallelToolCalls bool
	HasMaxOutputTokens        bool
	MaxOutputTokens           int
	HasRequestTimeoutSeconds  bool
	RequestTimeoutSeconds     int
	HasExecutionTimeoutSecs   bool
	ExecutionTimeoutSeconds   int
	HasMaxConcurrency         bool
	MaxConcurrency            int
	HasTemperature            bool
	Temperature               *float64
	HasEnabled                bool
	Enabled                   bool
	HasVisibleToUsers         bool
	VisibleToUsers            bool
	HasScenarioLabel          bool
	ScenarioLabel             *string
	HasScenarioDescription    bool
	ScenarioDescription       *string
	HasSupportsVision         bool
	SupportsVision            bool
}

func (p *ModelProfileUpdatePatch) HasUpdates() bool {
	return p.HasName || p.HasBaseURL || p.HasModel || p.HasAPIKey || p.HasContextWindowTokens ||
		p.HasTokenizerEncoding || p.HasSupportsStream || p.HasSupportsTools || p.HasSupportsParallelTools ||
		p.HasMaxOutputTokens || p.HasRequestTimeoutSeconds || p.HasExecutionTimeoutSecs || p.HasMaxConcurrency ||
		p.HasTemperature || p.HasEnabled || p.HasVisibleToUsers || p.HasScenarioLabel ||
		p.HasScenarioDescription || p.HasSupportsVision
}

func ParseModelProfileUpdatePatch(raw []byte) (*ModelProfileUpdatePatch, error) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil || m == nil {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	for k, v := range m {
		if !patchAllowedFields[k] {
			return nil, web.ErrUnprocessable("llm_model_profile_invalid")
		}
		if strings.TrimSpace(string(v)) == "null" && !patchNullableFields[k] {
			return nil, web.ErrUnprocessable("llm_model_profile_invalid")
		}
	}
	p := &ModelProfileUpdatePatch{}
	invalid := web.ErrUnprocessable("llm_model_profile_invalid")
	if v, ok := m["expected_version"]; ok && strings.TrimSpace(string(v)) != "null" {
		var iv int
		if err := json.Unmarshal(v, &iv); err != nil || iv < 1 {
			return nil, invalid
		}
		p.ExpectedVersion = &iv
	}
	if v, ok := m["name"]; ok {
		p.HasName = true
		if err := json.Unmarshal(v, &p.Name); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["base_url"]; ok {
		p.HasBaseURL = true
		if err := json.Unmarshal(v, &p.BaseURL); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["model"]; ok {
		p.HasModel = true
		if err := json.Unmarshal(v, &p.Model); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["api_key"]; ok {
		p.HasAPIKey = true
		if strings.TrimSpace(string(v)) != "null" {
			var s string
			if err := json.Unmarshal(v, &s); err != nil {
				return nil, invalid
			}
			p.APIKey = &s
		}
	}
	if v, ok := m["context_window_tokens"]; ok {
		p.HasContextWindowTokens = true
		if err := json.Unmarshal(v, &p.ContextWindowTokens); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["tokenizer_encoding"]; ok {
		p.HasTokenizerEncoding = true
		if err := json.Unmarshal(v, &p.TokenizerEncoding); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["supports_stream"]; ok {
		p.HasSupportsStream = true
		if err := json.Unmarshal(v, &p.SupportsStream); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["supports_tools"]; ok {
		p.HasSupportsTools = true
		if err := json.Unmarshal(v, &p.SupportsTools); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["supports_parallel_tool_calls"]; ok {
		p.HasSupportsParallelTools = true
		if err := json.Unmarshal(v, &p.SupportsParallelToolCalls); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["max_output_tokens"]; ok {
		p.HasMaxOutputTokens = true
		if err := json.Unmarshal(v, &p.MaxOutputTokens); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["request_timeout_seconds"]; ok {
		p.HasRequestTimeoutSeconds = true
		if err := json.Unmarshal(v, &p.RequestTimeoutSeconds); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["execution_timeout_seconds"]; ok {
		p.HasExecutionTimeoutSecs = true
		if err := json.Unmarshal(v, &p.ExecutionTimeoutSeconds); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["max_concurrency"]; ok {
		p.HasMaxConcurrency = true
		if err := json.Unmarshal(v, &p.MaxConcurrency); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["temperature"]; ok {
		p.HasTemperature = true
		if strings.TrimSpace(string(v)) != "null" {
			var f float64
			if err := json.Unmarshal(v, &f); err != nil {
				return nil, invalid
			}
			p.Temperature = &f
		}
	}
	if v, ok := m["enabled"]; ok {
		p.HasEnabled = true
		if err := json.Unmarshal(v, &p.Enabled); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["visible_to_users"]; ok {
		p.HasVisibleToUsers = true
		if err := json.Unmarshal(v, &p.VisibleToUsers); err != nil {
			return nil, invalid
		}
	}
	if v, ok := m["scenario_label"]; ok {
		p.HasScenarioLabel = true
		if strings.TrimSpace(string(v)) != "null" {
			var s string
			if err := json.Unmarshal(v, &s); err != nil {
				return nil, invalid
			}
			p.ScenarioLabel = &s
		}
	}
	if v, ok := m["scenario_description"]; ok {
		p.HasScenarioDescription = true
		if strings.TrimSpace(string(v)) != "null" {
			var s string
			if err := json.Unmarshal(v, &s); err != nil {
				return nil, invalid
			}
			p.ScenarioDescription = &s
		}
	}
	if v, ok := m["supports_vision"]; ok {
		p.HasSupportsVision = true
		if err := json.Unmarshal(v, &p.SupportsVision); err != nil {
			return nil, invalid
		}
	}
	if !p.HasUpdates() {
		return nil, invalid
	}
	return p, nil
}

type ModelProfileResponse struct {
	ID                        string    `json:"id"`
	Name                      string    `json:"name"`
	Protocol                  string    `json:"protocol"`
	BaseURL                   string    `json:"base_url"`
	Model                     string    `json:"model"`
	ContextWindowTokens       int       `json:"context_window_tokens"`
	TokenizerEncoding         string    `json:"tokenizer_encoding"`
	SupportsStream            bool      `json:"supports_stream"`
	SupportsTools             bool      `json:"supports_tools"`
	SupportsParallelToolCalls bool      `json:"supports_parallel_tool_calls"`
	MaxOutputTokens           int       `json:"max_output_tokens"`
	RequestTimeoutSeconds     int       `json:"request_timeout_seconds"`
	ExecutionTimeoutSeconds   int       `json:"execution_timeout_seconds"`
	MaxConcurrency            int       `json:"max_concurrency"`
	Temperature               *float64  `json:"temperature"`
	Enabled                   bool      `json:"enabled"`
	VisibleToUsers            bool      `json:"visible_to_users"`
	ScenarioLabel             *string   `json:"scenario_label"`
	ScenarioDescription       *string   `json:"scenario_description"`
	SupportsVision            bool      `json:"supports_vision"`
	Version                   int       `json:"version"`
	CreatedAt                 time.Time `json:"created_at"`
	UpdatedAt                 time.Time `json:"updated_at"`
}

func ModelProfileResponseFromEntity(r *entity.LlmModelProfileVersionEntity) ModelProfileResponse {
	ver := r.Version
	if ver == 0 {
		ver = 1
	}
	return ModelProfileResponse{
		ID:                        r.ID,
		Name:                      r.Name,
		Protocol:                  r.Protocol,
		BaseURL:                   r.BaseURL,
		Model:                     r.Model,
		ContextWindowTokens:       r.ContextWindowTokens,
		TokenizerEncoding:         r.TokenizerEncoding,
		SupportsStream:            r.SupportsStream,
		SupportsTools:             r.SupportsTools,
		SupportsParallelToolCalls: r.SupportsParallelToolCalls,
		MaxOutputTokens:           r.MaxOutputTokens,
		RequestTimeoutSeconds:     r.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   r.ExecutionTimeoutSeconds,
		MaxConcurrency:            r.MaxConcurrency,
		Temperature:               r.Temperature,
		Enabled:                   r.Enabled,
		VisibleToUsers:            r.VisibleToUsers,
		ScenarioLabel:             r.ScenarioLabel,
		ScenarioDescription:       r.ScenarioDescription,
		SupportsVision:            r.SupportsVision,
		Version:                   ver,
		CreatedAt:                 r.CreatedAt,
		UpdatedAt:                 r.UpdatedAt,
	}
}

type ModelProfileListResponse struct {
	Items            []ModelProfileResponse `json:"items"`
	DefaultProfileID *string                `json:"default_profile_id"`
}

type ModelProfileEnabledRequest struct {
	Enabled *bool `json:"enabled"`
}

type ModelProfileDefaultRequest struct {
	ProfileID string `json:"profile_id"`
}

type UserModelCatalogItemResponse struct {
	ID                  string  `json:"id"`
	Name                string  `json:"name"`
	ScenarioLabel       *string `json:"scenario_label"`
	ScenarioDescription *string `json:"scenario_description"`
	IsDefault           bool    `json:"is_default"`
	SupportsVision      bool    `json:"supports_vision"`
}

type UserModelCatalogResponse struct {
	Items          []UserModelCatalogItemResponse `json:"items"`
	DefaultModelID *string                        `json:"default_model_id"`
}

type CompressionPolicyRequest struct {
	CompressionModelProfileID string   `json:"compression_model_profile_id"`
	TriggerTokens             *int64   `json:"trigger_tokens"`
	RecentRatio               *float64 `json:"recent_ratio"`
	RecentTokenCap            *int64   `json:"recent_token_cap"`
	SummaryRatio              *float64 `json:"summary_ratio"`
	SummaryTokenCap           *int64   `json:"summary_token_cap"`
}

type CompressionPolicyResponse struct {
	ID                        *string    `json:"id"`
	CompressionModelProfileID *string    `json:"compression_model_profile_id"`
	TriggerTokens             *int64     `json:"trigger_tokens"`
	RecentRatio               *float64   `json:"recent_ratio"`
	RecentTokenCap            *int64     `json:"recent_token_cap"`
	SummaryRatio              *float64   `json:"summary_ratio"`
	SummaryTokenCap           *int64     `json:"summary_token_cap"`
	CreatedAt                 *time.Time `json:"created_at"`
}

func CompressionPolicyResponseFromEntity(r *entity.LlmCompressionPolicyVersionEntity) CompressionPolicyResponse {
	if r == nil {
		return CompressionPolicyResponse{}
	}
	id, pid := r.ID, r.CompressionModelProfileID
	tt, rr, rtc, sr, stc := r.TriggerTokens, r.RecentRatio, r.RecentTokenCap, r.SummaryRatio, r.SummaryTokenCap
	ca := r.CreatedAt
	return CompressionPolicyResponse{
		ID:                        &id,
		CompressionModelProfileID: &pid,
		TriggerTokens:             &tt,
		RecentRatio:               &rr,
		RecentTokenCap:            &rtc,
		SummaryRatio:              &sr,
		SummaryTokenCap:           &stc,
		CreatedAt:                 &ca,
	}
}

type ModelSnapshot struct {
	ID                        string   `json:"id"`
	Name                      string   `json:"name"`
	Model                     string   `json:"model"`
	ScenarioLabel             *string  `json:"scenario_label"`
	SupportsVision            bool     `json:"supports_vision"`
	Version                   int      `json:"version"`
	ContextWindowTokens       int      `json:"context_window_tokens"`
	TokenizerEncoding         string   `json:"tokenizer_encoding"`
	SupportsStream            bool     `json:"supports_stream"`
	SupportsTools             bool     `json:"supports_tools"`
	SupportsParallelToolCalls bool     `json:"supports_parallel_tool_calls"`
	MaxOutputTokens           int      `json:"max_output_tokens"`
	RequestTimeoutSeconds     int      `json:"request_timeout_seconds"`
	ExecutionTimeoutSeconds   int      `json:"execution_timeout_seconds"`
	MaxConcurrency            int      `json:"max_concurrency"`
	Temperature               *float64 `json:"temperature"`
}

func ModelSnapshotFromEntity(r *entity.LlmModelProfileVersionEntity) ModelSnapshot {
	ver := r.Version
	if ver == 0 {
		ver = 1
	}
	return ModelSnapshot{
		ID:                        r.ID,
		Name:                      r.Name,
		Model:                     r.Model,
		ScenarioLabel:             r.ScenarioLabel,
		SupportsVision:            r.SupportsVision,
		Version:                   ver,
		ContextWindowTokens:       r.ContextWindowTokens,
		TokenizerEncoding:         r.TokenizerEncoding,
		SupportsStream:            r.SupportsStream,
		SupportsTools:             r.SupportsTools,
		SupportsParallelToolCalls: r.SupportsParallelToolCalls,
		MaxOutputTokens:           r.MaxOutputTokens,
		RequestTimeoutSeconds:     r.RequestTimeoutSeconds,
		ExecutionTimeoutSeconds:   r.ExecutionTimeoutSeconds,
		MaxConcurrency:            r.MaxConcurrency,
		Temperature:               r.Temperature,
	}
}

type RuntimeModelProfile struct {
	ID                        string
	Name                      string
	BaseURL                   string
	Model                     string
	APIKey                    string
	ContextWindowTokens       int
	TokenizerEncoding         string
	SupportsStream            bool
	SupportsTools             bool
	SupportsParallelToolCalls bool
	MaxOutputTokens           int
	RequestTimeoutSeconds     int
	ExecutionTimeoutSeconds   int
	MaxConcurrency            int
	Temperature               *float64
	SupportsVision            bool
	Version                   int
}

type ValidatedProfileFields struct {
	Name                      string
	BaseURL                   string
	Model                     string
	ContextWindowTokens       int
	TokenizerEncoding         string
	SupportsStream            bool
	SupportsTools             bool
	SupportsParallelToolCalls bool
	MaxOutputTokens           int
	RequestTimeoutSeconds     int
	ExecutionTimeoutSeconds   int
	MaxConcurrency            int
	Temperature               *float64
	Enabled                   bool
	VisibleToUsers            bool
	ScenarioLabel             *string
	ScenarioDescription       *string
	SupportsVision            bool
}

func ValidateProfileFields(
	name, baseURL, modelName string,
	contextWindowTokens int,
	tokenizerEncoding string,
	supportsStream, supportsTools, supportsParallelToolCalls bool,
	maxOutputTokens, requestTimeoutSeconds, executionTimeoutSeconds, maxConcurrency int,
	temperature *float64,
	enabled, visibleToUsers bool,
	scenarioLabel, scenarioDescription *string,
	supportsVision bool,
	requireOutputStrictlyLessThanContext bool,
) (*ValidatedProfileFields, error) {
	invalid := web.ErrUnprocessable("llm_model_profile_invalid")
	if strings.TrimSpace(name) == "" || len([]rune(name)) > 120 || containsControlChar(name) {
		return nil, invalid
	}
	if strings.TrimSpace(modelName) == "" || len([]rune(modelName)) > 200 || containsControlChar(modelName) {
		return nil, invalid
	}
	if !isValidHTTPSBaseURL(baseURL) {
		return nil, invalid
	}
	if contextWindowTokens < 1 || contextWindowTokens > MaxContextWindowTokens {
		return nil, invalid
	}
	if !validTokenizerEncodings[tokenizerEncoding] {
		return nil, invalid
	}
	if supportsParallelToolCalls && !supportsTools {
		return nil, invalid
	}
	outputUpper := min(contextWindowTokens, MaxOutputTokens)
	if requireOutputStrictlyLessThanContext {
		outputUpper = min(contextWindowTokens-1, MaxOutputTokens)
	}
	if maxOutputTokens < 1 || maxOutputTokens > outputUpper {
		return nil, invalid
	}
	if requestTimeoutSeconds < 1 || requestTimeoutSeconds > 3600 {
		return nil, invalid
	}
	if executionTimeoutSeconds < 1 || executionTimeoutSeconds > 3600 {
		return nil, invalid
	}
	if maxConcurrency < 1 || maxConcurrency > 128 {
		return nil, invalid
	}
	if temperature != nil && (math.IsNaN(*temperature) || math.IsInf(*temperature, 0) || *temperature < 0.0 || *temperature > 2.0) {
		return nil, invalid
	}
	normLabel, err := NormalizeOptionalScenarioText(scenarioLabel, MaxScenarioLabelLength)
	if err != nil {
		return nil, err
	}
	normDesc, err := NormalizeOptionalScenarioText(scenarioDescription, MaxScenarioDescriptionLen)
	if err != nil {
		return nil, err
	}
	return &ValidatedProfileFields{
		Name:                      name,
		BaseURL:                   baseURL,
		Model:                     modelName,
		ContextWindowTokens:       contextWindowTokens,
		TokenizerEncoding:         tokenizerEncoding,
		SupportsStream:            supportsStream,
		SupportsTools:             supportsTools,
		SupportsParallelToolCalls: supportsParallelToolCalls,
		MaxOutputTokens:           maxOutputTokens,
		RequestTimeoutSeconds:     requestTimeoutSeconds,
		ExecutionTimeoutSeconds:   executionTimeoutSeconds,
		MaxConcurrency:            maxConcurrency,
		Temperature:               temperature,
		Enabled:                   enabled,
		VisibleToUsers:            visibleToUsers,
		ScenarioLabel:             normLabel,
		ScenarioDescription:       normDesc,
		SupportsVision:            supportsVision,
	}, nil
}

func ValidateAPIKey(apiKey string) error {
	if strings.TrimSpace(apiKey) == "" || strings.ContainsRune(apiKey, '\x00') {
		return web.ErrUnprocessable("llm_model_credential_invalid")
	}
	if len(`{"api_key":""}`)+len(apiKey) > crypto.MaxSecretBytes {
		return web.ErrUnprocessable("llm_model_credential_invalid")
	}
	return nil
}

func ValidateCompressionPolicy(profileID string, triggerTokens, recentCap, summaryCap int64, recentRatio, summaryRatio float64) error {
	if strings.TrimSpace(profileID) == "" || len(profileID) > 64 ||
		triggerTokens < 1 || triggerTokens > MaxCompressionTokenBudget ||
		math.IsNaN(recentRatio) || math.IsInf(recentRatio, 0) || recentRatio <= 0 || recentRatio >= 1 ||
		recentCap < 1 || recentCap > MaxCompressionTokenBudget ||
		math.IsNaN(summaryRatio) || math.IsInf(summaryRatio, 0) || summaryRatio <= 0 || summaryRatio >= 1 ||
		summaryCap < 1 || summaryCap > MaxCompressionTokenBudget ||
		recentRatio+summaryRatio >= 1.0 {
		return web.ErrUnprocessable("llm_compression_policy_invalid")
	}
	return nil
}

func NormalizeOptionalScenarioText(v *string, maxLen int) (*string, error) {
	if v == nil {
		return nil, nil
	}
	if containsControlChar(*v) {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	trimmed := strings.TrimSpace(*v)
	if trimmed == "" {
		return nil, nil
	}
	if len([]rune(trimmed)) > maxLen {
		return nil, web.ErrUnprocessable("llm_model_profile_invalid")
	}
	return &trimmed, nil
}

func isValidHTTPSBaseURL(raw string) bool {
	if len(raw) < 8 || len(raw) > 2048 {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || !strings.EqualFold(u.Scheme, "https") || strings.TrimSpace(u.Hostname()) == "" {
		return false
	}
	if u.User != nil || u.RawQuery != "" || u.Fragment != "" {
		return false
	}
	if portStr := u.Port(); portStr != "" {
		p, err := strconv.Atoi(portStr)
		if err != nil || p < 1 || p > 65535 {
			return false
		}
	}
	return true
}

func containsControlChar(s string) bool {
	for _, r := range s {
		if unicode.IsControl(r) {
			return true
		}
	}
	return false
}
