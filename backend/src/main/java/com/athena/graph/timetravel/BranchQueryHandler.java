package com.athena.graph.timetravel;

import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessageItem;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchSummary;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.graph.timetravel.TimeTravelModels.SiblingBranchRef;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

final class BranchQueryHandler {

    private final ThreadBranchMapper threadBranchMapper;
    private final ConversationMessageViewMapper messageViewMapper;

    BranchQueryHandler(
            ThreadBranchMapper threadBranchMapper,
            ConversationMessageViewMapper messageViewMapper) {
        this.threadBranchMapper = threadBranchMapper;
        this.messageViewMapper = messageViewMapper;
    }

    BranchTreeResponse listBranches(ThreadEntity thread) {
        List<ThreadBranchEntity> rows = threadBranchMapper.listByThreadId(thread.getId());
        String activeId = thread.getActiveBranchId();
        String defaultVersionId = thread.getDefaultGraphVersionId();
        List<BranchSummary> summaries = rows.stream()
                .map(row -> BranchSummary.fromEntity(row, activeId, defaultVersionId))
                .toList();
        return new BranchTreeResponse(thread.getId(), activeId, summaries);
    }

    BranchMessagesResponse listBranchMessages(ThreadEntity thread, String branchId) {
        String effectiveBranchId = branchId == null || branchId.isBlank()
                ? thread.getActiveBranchId()
                : branchId;
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(effectiveBranchId, thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        List<BranchMessageItem> messages = loadBranchMessagesWithSiblings(
                thread.getId(), branch.getId(), thread.getActiveBranchId());
        return new BranchMessagesResponse(
                thread.getId(),
                branch.getId(),
                thread.getActiveBranchId(),
                messages);
    }

    List<BranchMessageItem> loadBranchMessagesWithSiblings(
            String threadId, String branchId, String activeBranchId) {
        List<ConversationMessageViewEntity> messages =
                messageViewMapper.listAncestorChainMessages(threadId, branchId);
        List<ThreadBranchEntity> allBranches = threadBranchMapper.listByThreadId(threadId);
        Map<String, List<ThreadBranchEntity>> forksByBaseCkpt = new HashMap<>();
        for (ThreadBranchEntity b : allBranches) {
            if (b.getForkCheckpointId() != null && b.getStatus() == ThreadBranchStatus.ACTIVE) {
                forksByBaseCkpt.computeIfAbsent(b.getForkCheckpointId(), k -> new ArrayList<>()).add(b);
            }
        }
        List<BranchMessageItem> result = new ArrayList<>(messages.size());
        for (ConversationMessageViewEntity msg : messages) {
            List<ThreadBranchEntity> forks = forksByBaseCkpt.getOrDefault(msg.getCheckpointId(), List.of());
            List<SiblingBranchRef> siblings = buildSiblings(msg, forks, allBranches, activeBranchId);
            result.add(BranchMessageItem.fromEntity(msg, siblings));
        }
        return result;
    }

    private static List<SiblingBranchRef> buildSiblings(
            ConversationMessageViewEntity msg,
            List<ThreadBranchEntity> forks,
            List<ThreadBranchEntity> allBranches,
            String activeBranchId) {
        if (forks.isEmpty()) {
            return List.of();
        }
        List<SiblingBranchRef> siblings = new ArrayList<>(forks.size() + 1);
        String originBranchId = msg.getBranchId();
        boolean originIncluded = false;
        for (ThreadBranchEntity f : forks) {
            if (f.getId().equals(originBranchId)) {
                originIncluded = true;
            }
            siblings.add(new SiblingBranchRef(
                    f.getId(),
                    f.getName(),
                    f.getForkReason() == null ? ForkReason.ROOT.value() : f.getForkReason(),
                    f.getId().equals(activeBranchId),
                    f.getHeadCheckpointId()));
        }
        if (!originIncluded) {
            ThreadBranchEntity origin = allBranches.stream()
                    .filter(b -> b.getId().equals(originBranchId))
                    .findFirst()
                    .orElse(null);
            if (origin != null) {
                siblings.add(0, new SiblingBranchRef(
                        origin.getId(),
                        origin.getName(),
                        origin.getForkReason() == null ? ForkReason.ROOT.value() : origin.getForkReason(),
                        origin.getId().equals(activeBranchId),
                        origin.getHeadCheckpointId()));
            }
        }
        return siblings;
    }
}
