package worker

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"strings"
	"sync"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	"athena-golang/src/config/typehandler"
	llmclient "athena-golang/src/llm/client"
	llmservice "athena-golang/src/llm/service"
	msgentity "athena-golang/src/message/entity"
	msgrepository "athena-golang/src/message/repository"
	msgservice "athena-golang/src/message/service"
	runentity "athena-golang/src/run/entity"
	runrepository "athena-golang/src/run/repository"
	runservice "athena-golang/src/run/service"
	sessrepository "athena-golang/src/session/repository"
	toolrt "athena-golang/src/tool/runtime"
	toolservice "athena-golang/src/tool/service"
)

const defaultMaxAgentToolRounds = 12

// RunWorkerScheduler 对应 RunWorkerScheduler.java + RunExecutor.java + RunContextAssembler.java。
type RunWorkerScheduler struct {
	props               *config.AthenaProperties
	runRepository           *runrepository.RunRepository
	toolCallRepository      *runrepository.RunToolCallRepository
	inputRequestRepository  *runrepository.RunInputRequestRepository
	sessionRepository       *sessrepository.SessionRepository
	convMsgRepository       *msgrepository.ConversationMessageRepository
	execMsgWriter       *msgservice.ExecutionMessageWriter
	modelProfileService *llmservice.ModelProfileService
	llmClient           *llmclient.OpenAIStreamingClient
	toolBridge          *toolrt.AthenaToolExecutionBridge
	eventPublisher      *runservice.RunEventPublisher
	reasoningService    *runservice.RunReasoningService
	autoTitleService    *runservice.AutoTitleService
	contextAssembler    *RunContextAssembler
	subagentCoordinator *SubagentRunCoordinator
	workerID            string
}

func NewRunWorkerScheduler(
	props *config.AthenaProperties,
	runRepository *runrepository.RunRepository,
	toolCallRepository *runrepository.RunToolCallRepository,
	inputRequestRepository *runrepository.RunInputRequestRepository,
	sessionRepository *sessrepository.SessionRepository,
	convMsgRepository *msgrepository.ConversationMessageRepository,
	execMsgWriter *msgservice.ExecutionMessageWriter,
	modelProfileService *llmservice.ModelProfileService,
	llmClient *llmclient.OpenAIStreamingClient,
	toolBridge *toolrt.AthenaToolExecutionBridge,
	eventPublisher *runservice.RunEventPublisher,
	reasoningService *runservice.RunReasoningService,
	autoTitleService *runservice.AutoTitleService,
	contextAssembler *RunContextAssembler,
	subagentCoordinator *SubagentRunCoordinator,
) *RunWorkerScheduler {
	return &RunWorkerScheduler{
		props:               props,
		runRepository:           runRepository,
		toolCallRepository:      toolCallRepository,
		inputRequestRepository:  inputRequestRepository,
		sessionRepository:       sessionRepository,
		convMsgRepository:       convMsgRepository,
		execMsgWriter:       execMsgWriter,
		modelProfileService: modelProfileService,
		llmClient:           llmClient,
		toolBridge:          toolBridge,
		eventPublisher:      eventPublisher,
		reasoningService:    reasoningService,
		autoTitleService:    autoTitleService,
		contextAssembler:    contextAssembler,
		subagentCoordinator: subagentCoordinator,
		workerID:            common.NewID("rw"),
	}
}

func (w *RunWorkerScheduler) Run(ctx context.Context) {
	concurrency := 4
	if w.props != nil && w.props.Workers.Run.WorkerConcurrency > 0 {
		concurrency = w.props.Workers.Run.WorkerConcurrency
	}
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		w.reclaimLoop(ctx)
	}()
	for i := 0; i < concurrency; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			w.pollLoop(ctx)
		}()
	}
	wg.Wait()
}

func (w *RunWorkerScheduler) reclaimLoop(ctx context.Context) {
	interval := 5 * time.Second
	if w.props != nil && w.props.Workers.Run.ReclaimSeconds > 0 {
		interval = time.Duration(w.props.Workers.Run.ReclaimSeconds * float64(time.Second))
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if reclaimed, err := w.runRepository.ReclaimExpiredLeases(config.NowUTC()); err == nil && reclaimed > 0 {
				log.Printf("run_worker reclaimed expired leases count=%d", reclaimed)
			}
		}
	}
}

func (w *RunWorkerScheduler) pollLoop(ctx context.Context) {
	pollDur := time.Second
	if w.props != nil && w.props.Workers.Run.QueuePollSeconds > 0 {
		pollDur = time.Duration(w.props.Workers.Run.QueuePollSeconds * float64(time.Second))
	}
	ticker := time.NewTicker(pollDur)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			now := config.NowUTC()
			leaseSec := 30
			if w.props != nil && w.props.Workers.Run.LeaseSeconds > 0 {
				leaseSec = w.props.Workers.Run.LeaseSeconds
			}
			run, err := w.runRepository.ClaimNextQueued(w.workerID, now.Add(time.Duration(leaseSec)*time.Second), now)
			if err != nil {
				log.Printf("run_worker claim err=%v", err)
				continue
			}
			if run != nil {
				w.executeRun(ctx, run)
			}
		}
	}
}

func (w *RunWorkerScheduler) maxToolRounds() int64 {
	if w.props != nil && w.props.Workers.Run.MaxToolRounds > 0 {
		return int64(w.props.Workers.Run.MaxToolRounds)
	}
	return defaultMaxAgentToolRounds
}

func (w *RunWorkerScheduler) toolConcurrency() int {
	if w.props != nil && w.props.Workers.Run.ToolConcurrency > 0 {
		return w.props.Workers.Run.ToolConcurrency
	}
	return 4
}

func (w *RunWorkerScheduler) executeRun(ctx context.Context, run *runentity.RunEntity) {
	hbCtx, hbCancel := context.WithCancel(ctx)
	defer hbCancel()
	go w.heartbeatLoop(hbCtx, run.ID)

	failRun := func(code string) {
		now := config.NowUTC()
		run.Status = "failed"
		run.SafeErrorCode = &code
		run.FinishedAt = &now
		run.UpdatedAt = now
		if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); !ok {
			return
		}
		_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "failed", map[string]any{"error_code": code})
		if run.ParentRunID != nil && w.subagentCoordinator != nil {
			w.subagentCoordinator.OnSubRunTerminal(ctx, run, "failed", "", &code)
		}
	}

	profileID := ""
	if run.ModelConfigVersionID != nil {
		profileID = *run.ModelConfigVersionID
	}
	runtimeProfile, err := w.modelProfileService.ResolveRuntimeCredentials(profileID)
	if err != nil {
		failRun("llm_model_credential_invalid")
		return
	}

	messages, err := w.contextAssembler.BuildMessagesWithCompression(ctx, run, runtimeProfile)
	if err != nil {
		failRun("context_assembly_failed")
		return
	}

	var allowedToolIDs []string
	if run.ToolSnapshot != nil {
		if rawAllowed, ok := run.ToolSnapshot["allowed_tool_ids"].([]any); ok {
			for _, item := range rawAllowed {
				if s, ok := item.(string); ok {
					allowedToolIDs = append(allowedToolIDs, s)
				}
			}
		}
	}
	tools, _ := w.toolBridge.ListAvailableToolsForUser(run.OwnerID, allowedToolIDs)
	toolDefs := make([]map[string]any, 0, len(tools))
	toolByName := map[string]toolrt.ToolDescriptor{}
	for _, t := range tools {
		if run.ParentRunID != nil && (t.ToolID == toolrt.DispatchSubagentsToolID || t.ToolID == toolrt.RequestUserInputToolID) {
			continue
		}
		toolByName[t.ModelName] = t
		toolDefs = append(toolDefs, map[string]any{
			"type": "function",
			"function": map[string]any{
				"name":        t.ModelName,
				"description": t.Description,
				"parameters":  t.InputSchema,
			},
		})
	}

	_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "started", map[string]any{"status": "running"})

	var finalText string
	var totalIn, totalOut int
	var callOrdinal int64
	var startRound int64 = 1

	existingCalls, _ := w.toolCallRepository.ListByRunID(run.ID)
	if len(existingCalls) > 0 {
		execMsgs, _ := w.execMsgWriter.ListByRunID(run.ID)
		for _, em := range execMsgs {
			switch em.Role {
			case "assistant":
				var tcs []map[string]any
				for _, rp := range em.Parts {
					pm, ok := rp.(map[string]any)
					if !ok || pm["type"] != "tool_call" {
						continue
					}
					tcID, _ := pm["tool_call_id"].(string)
					name, _ := pm["name"].(string)
					argBytes, _ := json.Marshal(pm["arguments"])
					tcs = append(tcs, map[string]any{
						"id":   tcID,
						"type": "function",
						"function": map[string]any{
							"name":      name,
							"arguments": string(argBytes),
						},
					})
				}
				if len(tcs) > 0 {
					messages = append(messages, llmclient.ChatMessage{Role: "assistant", ToolCalls: tcs})
				}
			case "tool":
				if em.ToolCallID != nil {
					var txt string
					for _, rp := range em.Parts {
						if pm, ok := rp.(map[string]any); ok {
							if s, ok := pm["text"].(string); ok {
								txt = s
								break
							}
						}
					}
					messages = append(messages, llmclient.ToolResultMessage(*em.ToolCallID, txt))
				}
			}
		}

		for i := range existingCalls {
			tc := &existingCalls[i]
			if tc.Ordinal > callOrdinal {
				callOrdinal = tc.Ordinal
			}
			if tc.Round >= startRound {
				startRound = tc.Round + 1
			}
			if tc.Status == "approved" && tc.ResultMessageID == nil {
				desc, ok := toolByName[tc.ModelName]
				if !ok {
					errMsg := `{"error":"tool_not_found"}`
					doneAt := config.NowUTC()
					resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, tc.ToolCallID, errMsg, &doneAt)
					tc.Status = "failed"
					ec := "tool_not_found"
					tc.SafeErrorCode = &ec
					tc.ResultMessageID = &resID
					tc.FinishedAt = &doneAt
					_ = w.toolCallRepository.UpdateByID(tc)
					messages = append(messages, llmclient.ToolResultMessage(tc.ToolCallID, errMsg))
					continue
				}
				startAt := config.NowUTC()
				tc.Status = "executing"
				tc.StartedAt = &startAt
				_ = w.toolCallRepository.UpdateByID(tc)
				args := map[string]any{}
				if tc.CallMessageID != nil {
					for _, em := range execMsgs {
						if em.ID == *tc.CallMessageID {
							for _, rp := range em.Parts {
								if pm, ok := rp.(map[string]any); ok && pm["type"] == "tool_call" && pm["tool_call_id"] == tc.ToolCallID {
									if a, ok := pm["arguments"].(map[string]any); ok {
										args = a
									}
								}
							}
						}
					}
				}
				if desc.ModelName == "sandbox_execute" && tc.ApprovedPayloadSHA256 != nil && *tc.ApprovedPayloadSHA256 != "" {
					script, _ := args["script"].(string)
					if common.SHA256HexString(script) != *tc.ApprovedPayloadSHA256 {
						errCode := "sandbox_approval_hash_mismatch"
						errMsg := `{"error":"sandbox_approval_hash_mismatch"}`
						doneAt := config.NowUTC()
						resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, tc.ToolCallID, errMsg, &doneAt)
						tc.Status = "failed"
						tc.SafeErrorCode = &errCode
						tc.ResultMessageID = &resID
						tc.FinishedAt = &doneAt
						_ = w.toolCallRepository.UpdateByID(tc)
						messages = append(messages, llmclient.ToolResultMessage(tc.ToolCallID, errMsg))
						continue
					}
				}
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "tool_call_started", map[string]any{"tool_call_id": tc.ToolCallID, "tool_name": desc.ModelName})
				output, execErr := w.toolBridge.ExecuteToolWithKnowledgeBases(ctx, &desc, run.ID, run.SessionID, run.OwnerID, tc.ID, args, []string(run.KnowledgeBaseIDs))
				doneAt := config.NowUTC()
				tc.FinishedAt = &doneAt
				if execErr != nil {
					tc.Status = "failed"
					ec := execErr.Error()
					tc.SafeErrorCode = &ec
					output = `{"error":"` + ec + `"}`
				} else {
					tc.Status = "completed"
					if desc.McpTool != nil {
						tc.Outcome = toolservice.ProjectMCPResult(output, desc.McpTool.ResultLabelsJSON)
					}
				}
				resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, tc.ToolCallID, output, &doneAt)
				tc.ResultMessageID = &resID
				_ = w.toolCallRepository.UpdateByID(tc)
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "tool_call_finished", map[string]any{"tool_call_id": tc.ToolCallID, "tool_name": desc.ModelName, "status": tc.Status})
				messages = append(messages, llmclient.ToolResultMessage(tc.ToolCallID, output))
			} else if tc.ToolID == toolrt.RequestUserInputToolID && tc.ResultMessageID == nil && w.inputRequestRepository != nil {
				if answered, err := w.inputRequestRepository.ListAnsweredByRunID(run.ID); err == nil && len(answered) > 0 {
					latestAns := answered[len(answered)-1]
					ansText := ""
					if latestAns.AnswerText != nil {
						ansText = *latestAns.AnswerText
					}
					outBytes, _ := json.Marshal(map[string]any{"answer": ansText})
					doneAt := config.NowUTC()
					resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, tc.ToolCallID, string(outBytes), &doneAt)
					tc.Status = "completed"
					tc.ResultMessageID = &resID
					tc.FinishedAt = &doneAt
					_ = w.toolCallRepository.UpdateByID(tc)
					messages = append(messages, llmclient.ToolResultMessage(tc.ToolCallID, string(outBytes)))
				}
			} else if tc.Status == "cancelled" && tc.ResultMessageID == nil {
				rejMsg := `{"error":"tool_approval_rejected"}`
				doneAt := config.NowUTC()
				resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, tc.ToolCallID, rejMsg, &doneAt)
				tc.ResultMessageID = &resID
				tc.FinishedAt = &doneAt
				_ = w.toolCallRepository.UpdateByID(tc)
				messages = append(messages, llmclient.ToolResultMessage(tc.ToolCallID, rejMsg))
			}
		}
	}

	maxRounds := w.maxToolRounds()
	for round := startRound; round <= maxRounds; round++ {
		if cancelled, _ := w.runRepository.IsCancelRequested(run.ID); cancelled {
			now := config.NowUTC()
			run.Status = "cancelled"
			run.FinishedAt = &now
			run.UpdatedAt = now
			if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); ok {
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "cancelled", map[string]any{})
				if run.ParentRunID != nil && w.subagentCoordinator != nil {
					w.subagentCoordinator.OnSubRunTerminal(ctx, run, "cancelled", "", nil)
				}
			}
			return
		}

		res, err := w.llmClient.Stream(ctx, runtimeProfile, &llmclient.ChatCompletionRequest{
			Messages: messages,
			Tools:    toolDefs,
		}, &llmclient.StreamListener{
			OnContentDelta: func(delta string) {
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "text_delta", map[string]any{"text": delta})
			},
			OnReasoningDelta: func(delta string) {
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "reasoning_delta", map[string]any{"round_no": round, "text": delta})
			},
		}, func() bool {
			c, _ := w.runRepository.IsCancelRequested(run.ID)
			return c
		})
		if err != nil {
			var llmErr *llmclient.LlmClientError
			if errors.As(err, &llmErr) && llmErr.ErrorCode != "" {
				failRun(llmErr.ErrorCode)
				return
			}
			failRun("llm_provider_error")
			return
		}
		if res.Usage.InputTokens != nil {
			totalIn += *res.Usage.InputTokens
		}
		if res.Usage.OutputTokens != nil {
			totalOut += *res.Usage.OutputTokens
		}
		run.LlmRequestCount++
		if strings.TrimSpace(res.ReasoningContent) != "" {
			if err := w.reasoningService.SaveRound(run.ID, round, res.ReasoningContent); err == nil {
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "run_reasoning_round_saved", map[string]any{"round_no": round})
			}
		}

		if len(res.ToolCalls) == 0 {
			finalText = res.Content
			break
		}

		type parsedCall struct {
			tc               llmclient.MergedToolCall
			desc             toolrt.ToolDescriptor
			found            bool
			args             map[string]any
			requiresApproval bool
			ordinal          int64
		}

		assistantTCs := make([]map[string]any, 0, len(res.ToolCalls))
		execParts := make([]any, 0, len(res.ToolCalls))
		batch := make([]parsedCall, 0, len(res.ToolCalls))
		batchNeedsApproval := false

		for _, tc := range res.ToolCalls {
			assistantTCs = append(assistantTCs, map[string]any{
				"id":   tc.ID,
				"type": "function",
				"function": map[string]any{
					"name":      tc.Name,
					"arguments": tc.Arguments,
				},
			})
			var argsMap map[string]any
			_ = json.Unmarshal([]byte(tc.Arguments), &argsMap)
			if argsMap == nil {
				argsMap = map[string]any{}
			}
			execParts = append(execParts, map[string]any{
				"type":         "tool_call",
				"tool_call_id": tc.ID,
				"name":         tc.Name,
				"arguments":    argsMap,
			})
			callOrdinal++
			desc, ok := toolByName[tc.Name]
			reqApp := ok && w.toolBridge.ResolveToolCallRequiresApproval(run.OwnerID, &desc, argsMap)
			if reqApp {
				batchNeedsApproval = true
			}
			batch = append(batch, parsedCall{
				tc:               tc,
				desc:             desc,
				found:            ok,
				args:             argsMap,
				requiresApproval: reqApp,
				ordinal:          callOrdinal,
			})
		}

		nowCall := config.NowUTC()
		callMsgID, err := w.execMsgWriter.WriteParts("", run.SessionID, run.ID, "assistant", execParts, nil, nil, &nowCall)
		if err != nil {
			failRun("message_persist_failed")
			return
		}
		messages = append(messages, llmclient.ChatMessage{
			Role:      "assistant",
			Content:   res.Content,
			ToolCalls: assistantTCs,
		})

		// 若本批次存在需审批工具，统一落库并挂起，避免同一批次内前序工具提前产生副作用
		if batchNeedsApproval {
			now := config.NowUTC()
			for _, item := range batch {
				if !item.found {
					continue
				}
				status := "approved"
				if item.requiresApproval {
					status = "pending_approval"
				}
				var payloadHash *string
				if item.desc.ModelName == "sandbox_execute" {
					script, _ := item.args["script"].(string)
					h := common.SHA256HexString(script)
					payloadHash = &h
				}
				var skillProj typehandler.JSONMap
				if item.desc.ToolID == toolrt.SkillExecuteToolID {
					slug, _ := item.args["slug"].(string)
					scriptPath, _ := item.args["script_path"].(string)
					params, _ := item.args["parameters"].(map[string]any)
					skillProj = typehandler.JSONMap{
						"call_id":      item.tc.ID,
						"skill_slug":   strings.TrimSpace(slug),
						"script_label": strings.TrimSpace(scriptPath),
						"parameters":   params,
						"input_files":  []string(run.InputFileIDs),
						"can_approve":  true,
					}
				}
				rec := &runentity.RunToolCallEntity{
					ID:                    common.NewID("rtc"),
					RunID:                 run.ID,
					SessionID:             run.SessionID,
					ToolCallID:            item.tc.ID,
					Ordinal:               item.ordinal,
					ToolID:                item.desc.ToolID,
					ToolKind:              item.desc.Source,
					ModelName:             item.desc.ModelName,
					ExecutionEpoch:        run.ExecutionEpoch,
					Status:                status,
					CallMessageID:         &callMsgID,
					RequiresApproval:      item.requiresApproval,
					RequestedAt:           &now,
					ApprovedPayloadSHA256: payloadHash,
					SafeSkillProjection:   skillProj,
					Round:                 round,
				}
				if err := w.toolCallRepository.Insert(rec); err != nil {
					failRun("tool_call_persist_failed")
					return
				}
			}
			run.Status = "waiting_for_approval"
			run.UpdatedAt = now
			if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); ok {
				_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "waiting_for_approval", map[string]any{"round_no": round})
			}
			return
		}

		// 处理交互式挂起工具（request_user_input / dispatch_subagents）与并发执行普通工具批次
		type regularJob struct {
			idx  int
			item parsedCall
			rec  *runentity.RunToolCallEntity
		}
		results := make([]llmclient.ChatMessage, len(batch))
		var regularJobs []regularJob

		for i, item := range batch {
			if !item.found {
				results[i] = llmclient.ToolResultMessage(item.tc.ID, `{"error":"tool_not_found"}`)
				continue
			}
			now := config.NowUTC()
			if item.desc.ToolID == toolrt.RequestUserInputToolID && w.inputRequestRepository != nil {
				question, _ := item.args["question"].(string)
				if strings.TrimSpace(question) == "" {
					question = "请补充必要信息以继续"
				}
				rec := &runentity.RunToolCallEntity{
					ID:               common.NewID("rtc"),
					RunID:            run.ID,
					SessionID:        run.SessionID,
					ToolCallID:       item.tc.ID,
					Ordinal:          item.ordinal,
					ToolID:           item.desc.ToolID,
					ToolKind:         item.desc.Source,
					ModelName:        item.desc.ModelName,
					ExecutionEpoch:   run.ExecutionEpoch,
					Status:           "waiting_input",
					CallMessageID:    &callMsgID,
					RequiresApproval: false,
					StartedAt:        &now,
					Round:            round,
				}
				if err := w.toolCallRepository.Insert(rec); err != nil {
					failRun("tool_call_persist_failed")
					return
				}
				ir := &runentity.RunInputRequestEntity{
					ID:         common.NewID("rir"),
					RunID:      run.ID,
					SessionID:  run.SessionID,
					Status:     "pending",
					Prompt:     strings.TrimSpace(question),
					SchemaJSON: typehandler.JSONMap(item.args),
					CreatedAt:  now,
				}
				if err := w.inputRequestRepository.Insert(ir); err != nil {
					failRun("input_request_persist_failed")
					return
				}
				run.Status = "waiting_for_input"
				run.UpdatedAt = now
				if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); ok {
					_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "waiting_for_input", map[string]any{
						"input_request_id": ir.ID,
						"prompt":           ir.Prompt,
						"round_no":         round,
					})
				}
				return
			}

			if item.desc.ToolID == toolrt.DispatchSubagentsToolID && w.subagentCoordinator != nil {
				rec := &runentity.RunToolCallEntity{
					ID:               common.NewID("rtc"),
					RunID:            run.ID,
					SessionID:        run.SessionID,
					ToolCallID:       item.tc.ID,
					Ordinal:          item.ordinal,
					ToolID:           item.desc.ToolID,
					ToolKind:         item.desc.Source,
					ModelName:        item.desc.ModelName,
					ExecutionEpoch:   run.ExecutionEpoch,
					Status:           "executing",
					CallMessageID:    &callMsgID,
					RequiresApproval: false,
					StartedAt:        &now,
					Round:            round,
				}
				if err := w.toolCallRepository.Insert(rec); err != nil {
					failRun("tool_call_persist_failed")
					return
				}
				suspended, immediateOut := w.subagentCoordinator.DispatchAndSuspendParent(ctx, run, rec, item.args)
				if suspended {
					return
				}
				doneAt := config.NowUTC()
				rec.Status = "failed"
				ec := "subagent_dispatch_failed"
				rec.SafeErrorCode = &ec
				rec.FinishedAt = &doneAt
				resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, item.tc.ID, immediateOut, &doneAt)
				rec.ResultMessageID = &resID
				_ = w.toolCallRepository.UpdateByID(rec)
				results[i] = llmclient.ToolResultMessage(item.tc.ID, immediateOut)
				continue
			}

			rec := &runentity.RunToolCallEntity{
				ID:               common.NewID("rtc"),
				RunID:            run.ID,
				SessionID:        run.SessionID,
				ToolCallID:       item.tc.ID,
				Ordinal:          item.ordinal,
				ToolID:           item.desc.ToolID,
				ToolKind:         item.desc.Source,
				ModelName:        item.desc.ModelName,
				ExecutionEpoch:   run.ExecutionEpoch,
				Status:           "executing",
				CallMessageID:    &callMsgID,
				RequiresApproval: false,
				StartedAt:        &now,
				Round:            round,
			}
			if err := w.toolCallRepository.Insert(rec); err != nil {
				failRun("tool_call_persist_failed")
				return
			}
			regularJobs = append(regularJobs, regularJob{idx: i, item: item, rec: rec})
		}

		// 并发执行本批次免审批普通工具，按原始顺序回填结果
		if len(regularJobs) > 0 {
			sem := make(chan struct{}, w.toolConcurrency())
			var wg sync.WaitGroup
			for _, job := range regularJobs {
				wg.Add(1)
				go func(j regularJob) {
					defer wg.Done()
					sem <- struct{}{}
					defer func() { <-sem }()
					_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "tool_call_started", map[string]any{"tool_call_id": j.item.tc.ID, "tool_name": j.item.desc.ModelName})
					descCopy := j.item.desc
					output, execErr := w.toolBridge.ExecuteToolWithKnowledgeBases(ctx, &descCopy, run.ID, run.SessionID, run.OwnerID, j.rec.ID, j.item.args, []string(run.KnowledgeBaseIDs))
					doneAt := config.NowUTC()
					j.rec.FinishedAt = &doneAt
					if execErr != nil {
						j.rec.Status = "failed"
						ec := execErr.Error()
						j.rec.SafeErrorCode = &ec
						output = `{"error":"` + ec + `"}`
					} else {
						j.rec.Status = "completed"
						if descCopy.McpTool != nil {
							j.rec.Outcome = toolservice.ProjectMCPResult(output, descCopy.McpTool.ResultLabelsJSON)
						}
					}
					resID, _ := w.execMsgWriter.WriteToolResult("", run.SessionID, run.ID, j.item.tc.ID, output, &doneAt)
					j.rec.ResultMessageID = &resID
					_ = w.toolCallRepository.UpdateByID(j.rec)
					_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "tool_call_finished", map[string]any{"tool_call_id": j.item.tc.ID, "tool_name": j.item.desc.ModelName, "status": j.rec.Status})
					results[j.idx] = llmclient.ToolResultMessage(j.item.tc.ID, output)
				}(job)
			}
			wg.Wait()
		}

		for _, msg := range results {
			if msg.Role != "" {
				messages = append(messages, msg)
			}
		}
	}

	now := config.NowUTC()
	if run.ParentRunID != nil {
		reportID, _ := w.execMsgWriter.WriteParts("", run.SessionID, run.ID, "assistant", []any{
			map[string]any{"type": "text", "text": finalText},
		}, nil, nil, &now)
		run.Status = "completed"
		if reportID != "" {
			run.ReportMessageID = &reportID
		}
		run.Usage = typehandler.JSONMap{
			"input_tokens":  totalIn,
			"output_tokens": totalOut,
			"total_tokens":  totalIn + totalOut,
		}
		run.FinishedAt = &now
		run.UpdatedAt = now
		if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); !ok {
			return
		}
		_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "completed", map[string]any{
			"report_message_id": reportID,
			"usage":             run.Usage,
		})
		if w.subagentCoordinator != nil {
			w.subagentCoordinator.OnSubRunTerminal(ctx, run, "completed", finalText, nil)
		}
		return
	}

	seq, err := w.sessionRepository.IncrementSequence(run.SessionID, 1, now)
	if err != nil {
		failRun("message_persist_failed")
		return
	}
	turnID := common.NewID("turn")
	if run.TriggerMessageID != nil {
		if trig, err := w.convMsgRepository.SelectByID(*run.TriggerMessageID); err == nil && trig != nil && trig.ContextTurnID != nil {
			turnID = *trig.ContextTurnID
		}
	}
	reportID := common.NewID("cmsg")
	_ = w.convMsgRepository.Insert(&msgentity.ConversationMessageEntity{
		ID:               reportID,
		SessionID:        run.SessionID,
		Role:             "assistant",
		Status:           "completed",
		Sequence:         seq,
		Parts:            typehandler.JSONList{map[string]any{"type": "text", "text": finalText}},
		ReplyToMessageID: run.TriggerMessageID,
		RunID:            &run.ID,
		ContextTurnID:    &turnID,
		CreatedAt:        now,
		CompletedAt:      &now,
		Metadata:         typehandler.JSONMap{},
	})
	run.Status = "completed"
	run.ReportMessageID = &reportID
	run.Usage = typehandler.JSONMap{
		"input_tokens":  totalIn,
		"output_tokens": totalOut,
		"total_tokens":  totalIn + totalOut,
	}
	run.FinishedAt = &now
	run.UpdatedAt = now
	if ok, _ := w.runRepository.UpdateByIDWithEpoch(run); !ok {
		return
	}
	_, _ = w.eventPublisher.Publish(ctx, run.ID, run.SessionID, "completed", map[string]any{
		"assistant_message_id": reportID,
		"report_message_id":    reportID,
		"usage":                run.Usage,
	})

	if run.ParentRunID == nil && w.autoTitleService != nil && run.TriggerMessageID != nil {
		if sess, err := w.sessionRepository.SelectByID(run.SessionID); err == nil && sess != nil && sess.Title == nil {
			if trig, err := w.convMsgRepository.SelectByID(*run.TriggerMessageID); err == nil && trig != nil {
				var sb strings.Builder
				for _, p := range trig.Parts {
					if pm, ok := p.(map[string]any); ok {
						if txt, ok := pm["text"].(string); ok {
							sb.WriteString(txt)
						}
					}
				}
				w.autoTitleService.ScheduleAutoTitleIfEmpty(run.OwnerID, run.SessionID, profileID, sb.String())
			}
		}
	}
}

func (w *RunWorkerScheduler) heartbeatLoop(ctx context.Context, runID string) {
	interval := 5 * time.Second
	lease := 30 * time.Second
	if w.props != nil {
		if w.props.Workers.Run.HeartbeatSeconds > 0 {
			interval = time.Duration(w.props.Workers.Run.HeartbeatSeconds) * time.Second
		}
		if w.props.Workers.Run.LeaseSeconds > 0 {
			lease = time.Duration(w.props.Workers.Run.LeaseSeconds) * time.Second
		}
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			now := config.NowUTC()
			_ = w.runRepository.RenewLease(runID, w.workerID, now.Add(lease), now)
		}
	}
}
