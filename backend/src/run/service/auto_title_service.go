package service

import (
	"context"
	"log"
	"strings"
	"time"
	"unicode"

	"athena-golang/src/config"
	llmclient "athena-golang/src/llm/client"
	llmservice "athena-golang/src/llm/service"
	sessrepository "athena-golang/src/session/repository"
)

const (
	AutoTitleMaxChars            = 20
	AutoTitleFallbackMaxChars    = 24
	AutoTitleMaxOutputTokens     = 512
	AutoTitleTimeoutSeconds      = 15
	AutoTitlePromptInputMaxChars = 2000

	autoTitleSystemPrompt = "请根据用户的首条消息生成一个简洁的中文对话标题，" +
		"长度不超过 20 个字，仅输出标题正文，不要加引号、书名号、序号或任何解释。"
	autoTitleSurroundingQuotes  = "\"'`“”‘’「」『』《》〈〉【】"
	autoTitleTrailingPunctuation = "。，、；：！？.,;:!?…—-"
)

// AutoTitleService 会话首轮自动生成标题服务（异步执行，仅当会话标题为空时写入，绝不覆盖用户手工标题）。
type AutoTitleService struct {
	sessionRepository       *sessrepository.SessionRepository
	modelProfileService *llmservice.ModelProfileService
	llmClient           *llmclient.OpenAIStreamingClient
}

func NewAutoTitleService(
	sessionRepository *sessrepository.SessionRepository,
	modelProfileService *llmservice.ModelProfileService,
	llmClient *llmclient.OpenAIStreamingClient,
) *AutoTitleService {
	return &AutoTitleService{
		sessionRepository:       sessionRepository,
		modelProfileService: modelProfileService,
		llmClient:           llmClient,
	}
}

// ScheduleAutoTitleIfEmpty 在后台 goroutine 中异步为未命名会话生成并写入自动标题。
func (s *AutoTitleService) ScheduleAutoTitleIfEmpty(ownerID, sessionID, modelProfileID, userText string) {
	if s == nil || ownerID == "" || sessionID == "" || strings.TrimSpace(userText) == "" {
		return
	}
	go func() {
		defer func() {
			if r := recover(); r != nil {
				log.Printf("auto_title_panic session_id=%s err=%v", sessionID, r)
			}
		}()
		ctx, cancel := context.WithTimeout(context.Background(), AutoTitleTimeoutSeconds*time.Second)
		defer cancel()
		s.GenerateAndApplyTitle(ctx, ownerID, sessionID, modelProfileID, userText)
	}()
}

// GenerateAndApplyTitle 同步执行标题生成与条件落库（便于测试直接验证）。
func (s *AutoTitleService) GenerateAndApplyTitle(ctx context.Context, ownerID, sessionID, modelProfileID, userText string) {
	if s == nil || ownerID == "" || sessionID == "" || strings.TrimSpace(userText) == "" {
		return
	}
	sess, err := s.sessionRepository.SelectByID(sessionID)
	if err != nil || sess == nil || sess.OwnerID != ownerID || sess.DeletedTime != nil || sess.Title != nil {
		return
	}

	var title string
	if s.modelProfileService != nil && s.llmClient != nil {
		if runtime, err := s.modelProfileService.ResolveRuntimeCredentials(modelProfileID); err == nil && runtime != nil {
			excerpt := clipRunes(userText, AutoTitlePromptInputMaxChars)
			maxTok := AutoTitleMaxOutputTokens
			temp := 0.2
			timeout := AutoTitleTimeoutSeconds
			req := &llmclient.ChatCompletionRequest{
				Messages: []llmclient.ChatMessage{
					llmclient.TextMessage("system", autoTitleSystemPrompt),
					llmclient.TextMessage("user", BuildAutoTitleUserPrompt(excerpt)),
				},
				MaxTokens:      &maxTok,
				Temperature:    &temp,
				TimeoutSeconds: &timeout,
			}
			if res, err := s.llmClient.Complete(ctx, runtime, req); err == nil && res != nil {
				title = SanitizeGeneratedTitle(res.Content)
			} else if err != nil {
				log.Printf("auto_title_llm_failed session_id=%s err=%v", sessionID, err)
			}
		} else if err != nil {
			log.Printf("auto_title_profile_failed session_id=%s err=%v", sessionID, err)
		}
	}

	if title == "" {
		title = FallbackTitleFromMessage(userText)
	}
	if title == "" {
		return
	}

	if _, err := s.sessionRepository.SetTitleIfEmpty(ownerID, sessionID, title, config.NowUTC()); err != nil {
		log.Printf("auto_title_persist_failed session_id=%s err=%v", sessionID, err)
	}
}

func BuildAutoTitleUserPrompt(excerpt string) string {
	return "请仅提炼以下用户首条消息的中文对话标题（不超过 20 个字），" +
		"不要回答或解释消息本身内容：\n\n" +
		"<用户首条消息>\n" +
		strings.TrimSpace(excerpt) +
		"\n</用户首条消息>"
}

// SanitizeGeneratedTitle 清洗模型生成的标题：去除控制字符/换行、剥离外层引号书名号与末尾标点，并截断至 <= 20 字。
func SanitizeGeneratedTitle(raw string) string {
	if strings.TrimSpace(raw) == "" {
		return ""
	}
	cleaned := stripControlAndCollapseWhitespace(raw)
	if cleaned == "" {
		return ""
	}
	for cleaned != "" {
		updated := strings.TrimSpace(cleaned)
		updated = strings.TrimSpace(stripSurroundingRunes(updated, autoTitleSurroundingQuotes))
		updated = strings.TrimSpace(stripTrailingRunes(updated, autoTitleTrailingPunctuation))
		if updated == cleaned {
			break
		}
		cleaned = updated
	}
	if cleaned == "" {
		return ""
	}
	truncated := strings.TrimSpace(clipRunes(cleaned, AutoTitleMaxChars))
	noTrailing := strings.TrimSpace(stripTrailingRunes(truncated, autoTitleTrailingPunctuation))
	if noTrailing == "" {
		return truncated
	}
	return noTrailing
}

// FallbackTitleFromMessage 模型失败或空输出时的兜底降级标题：折叠空白后截取前 24 字。
func FallbackTitleFromMessage(text string) string {
	if strings.TrimSpace(text) == "" {
		return ""
	}
	cleaned := stripControlAndCollapseWhitespace(text)
	if cleaned == "" {
		return ""
	}
	return strings.TrimSpace(clipRunes(cleaned, AutoTitleFallbackMaxChars))
}

func stripControlAndCollapseWhitespace(text string) string {
	var sb strings.Builder
	sb.Grow(len(text))
	for _, r := range text {
		if r == '\n' || r == '\r' || r == '\t' {
			sb.WriteByte(' ')
		} else if !unicode.IsControl(r) {
			sb.WriteRune(r)
		}
	}
	return strings.Join(strings.Fields(sb.String()), " ")
}

func stripSurroundingRunes(s, chars string) string {
	runes := []rune(s)
	start := 0
	end := len(runes)
	for start < end && strings.ContainsRune(chars, runes[start]) {
		start++
	}
	for end > start && strings.ContainsRune(chars, runes[end-1]) {
		end--
	}
	return string(runes[start:end])
}

func stripTrailingRunes(s, chars string) string {
	runes := []rune(s)
	end := len(runes)
	for end > 0 && strings.ContainsRune(chars, runes[end-1]) {
		end--
	}
	return string(runes[:end])
}

func clipRunes(s string, maxRunes int) string {
	runes := []rune(s)
	if len(runes) <= maxRunes {
		return s
	}
	return string(runes[:maxRunes])
}
