package run

import (
	"context"
	"encoding/json"
	"time"

	goredis "github.com/redis/go-redis/v9"

	"athena-golang/src/auth/service"
	"athena-golang/src/message/service"
)

const (
	streamHeartbeatInterval = 15 * time.Second
	dbReconcileInterval     = 5 * time.Second
	dbPollFallbackInterval  = 1 * time.Second
)

// RunStreamService 结合 Redis Pub/Sub 实时增量推送与 PostgreSQL 权威快照对账。
type RunStreamService struct {
	runs  *RunService
	auth  *auth.AuthService
	redis *goredis.Client
}

// NewRunStreamService 创建 Run SSE 流服务。
func NewRunStreamService(runs *RunService, authSvc *auth.AuthService, redisClient *goredis.Client) *RunStreamService {
	return &RunStreamService{
		runs:  runs,
		auth:  authSvc,
		redis: redisClient,
	}
}

func ChannelName(runID string) string {
	return "athena:run:events:" + runID
}

// PublishEvent 向 Redis Pub/Sub 发布实时流事件（未配置 Redis 时直接跳过）。
func (s *RunStreamService) PublishEvent(ctx context.Context, runID string, evt RunStreamEvent) {
	if s == nil || s.redis == nil {
		return
	}
	evt.RunID = runID
	raw, err := json.Marshal(evt)
	if err != nil {
		return
	}
	pubCtx, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	_ = s.redis.Publish(pubCtx, ChannelName(runID), string(raw)).Err()
}

// Stream 持续向调用方 emit SSE 事件，直到 Run 进入终态/等待态、鉴权失效或连接断开。
func (s *RunStreamService) Stream(
	ctx context.Context,
	sessionID, userID, runID, cookieToken string,
	emit func(RunStreamEvent) error,
) error {
	var seq int64
	send := func(evt RunStreamEvent) error {
		evt.RunID = runID
		evt.StreamSequence = seq
		seq++
		return emit(evt)
	}
	snapshot := func(current *RunDTO) error {
		page, err := message.NewMessageService(s.runs.db).ListConversation(ctx, sessionID, userID, nil, 100)
		if err != nil {
			return err
		}
		events, nextEvent, err := s.runs.ListEvents(ctx, sessionID, userID, runID, 0, 100)
		if err != nil {
			return err
		}
		var assistantID *string
		reportID := current.ReportMessageID
		if current.Status == StatusCompleted {
			assistantID, reportID = current.ReportMessageID, nil
		}
		payload := map[string]any{
			"status": current.Status, "event_sequence": current.EventSequence,
			"assistant_message_id": assistantID, "report_message_id": reportID,
			"has_reasoning": current.HasReasoning,
			"messages":      page.Items, "messages_complete": !page.HasMore,
			"messages_before_sequence": page.NextBeforeSequence,
			"events":                   events, "events_complete": nextEvent == nil, "events_after_sequence": nextEvent,
			"subagent_tasks": current.SubagentTasks, "pending_subagent_inputs": current.PendingSubagentInputs,
			"pending_subagent_approvals": current.PendingSubagentApprovals,
		}
		event := RunStreamEvent{Type: "snapshot", RunID: runID, ExecutionEpoch: current.ExecutionEpoch, StreamSequence: seq, Payload: payload}
		if _, err := FormatSSEWire(event); err != nil {
			payload["messages"], payload["events"] = []any{}, []any{}
			payload["messages_complete"], payload["events_complete"] = false, false
			payload["messages_before_sequence"], payload["events_after_sequence"] = nil, nil
		}
		return send(event)
	}

	var pubsub *goredis.PubSub
	var msgCh <-chan *goredis.Message
	if s.redis != nil {
		pubsub = s.redis.Subscribe(ctx, ChannelName(runID))
		defer pubsub.Close()
		if _, err := pubsub.Receive(ctx); err == nil {
			msgCh = pubsub.Channel()
		}
	}

	// 1. 先发送权威初始快照
	snap, err := s.runs.Get(ctx, sessionID, userID, runID)
	if err != nil {
		return err
	}
	if err := snapshot(snap); err != nil {
		return err
	}
	if IsTerminalOrWaiting(snap.Status) {
		return nil
	}

	reconcileDur := dbReconcileInterval
	if msgCh == nil {
		reconcileDur = dbPollFallbackInterval
	}
	reconcileTicker := time.NewTicker(reconcileDur)
	defer reconcileTicker.Stop()

	hbTicker := time.NewTicker(streamHeartbeatInterval)
	defer hbTicker.Stop()

	for {
		select {
		case <-ctx.Done():
			return nil

		case msg, ok := <-msgCh:
			if !ok {
				msgCh = nil
				continue
			}
			var incoming RunStreamEvent
			if err := json.Unmarshal([]byte(msg.Payload), &incoming); err != nil {
				continue
			}
			if incoming.Type == "snapshot" {
				cur, err := s.runs.Get(ctx, sessionID, userID, runID)
				if err != nil {
					return err
				}
				if err := snapshot(cur); err != nil {
					return err
				}
				if IsTerminalOrWaiting(cur.Status) {
					return nil
				}
				continue
			}
			if err := send(incoming); err != nil {
				return err
			}

		case <-reconcileTicker.C:
			cur, err := s.runs.Get(ctx, sessionID, userID, runID)
			if err != nil {
				return nil
			}
			if IsTerminalOrWaiting(cur.Status) {
				return snapshot(cur)
			}
			if cur.Status == StatusWaitingForSubagents {
				if err := snapshot(cur); err != nil {
					return err
				}
			}

		case <-hbTicker.C:
			if s.auth != nil && cookieToken != "" {
				authCtx, err := s.auth.Authenticate(ctx, cookieToken)
				if err != nil || authCtx == nil {
					_ = send(RunStreamEvent{
						Type:    "interrupted",
						Payload: map[string]string{"reason": "not_authenticated"},
					})
					return nil
				}
			}
			if err := send(RunStreamEvent{
				Type:    "heartbeat",
				Payload: map[string]string{"ts": time.Now().UTC().Format(time.RFC3339)},
			}); err != nil {
				return err
			}
		}
	}
}
