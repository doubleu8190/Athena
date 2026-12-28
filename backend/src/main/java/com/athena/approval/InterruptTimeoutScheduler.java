package com.athena.approval;

import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class InterruptTimeoutScheduler {

    private static final Logger log = LoggerFactory.getLogger(InterruptTimeoutScheduler.class);
    private static final int BATCH_LIMIT = 50;

    private final InterruptTicketMapper ticketMapper;
    private final ApprovalTicketService approvalTicketService;
    private final Clock clock;

    @Autowired
    public InterruptTimeoutScheduler(
            InterruptTicketMapper ticketMapper,
            ApprovalTicketService approvalTicketService) {
        this(ticketMapper, approvalTicketService, Clock.systemUTC());
    }

    public InterruptTimeoutScheduler(
            InterruptTicketMapper ticketMapper,
            ApprovalTicketService approvalTicketService,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.approvalTicketService = approvalTicketService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 返回单次扫描处理过期审批工单的批量上限。
     */
    public int getBatchLimit() {
        return BATCH_LIMIT;
    }

    @Scheduled(fixedDelayString = "${athena.graph.interrupt-timeout-scan-ms:30000}")
    @Transactional(rollbackFor = Exception.class)
    public int scanAndProcessExpiredTickets() {
        Instant now = clock.instant();
        List<InterruptTicketEntity> expired =
                ticketMapper.selectExpiredPendingForUpdateSkipLocked(now, BATCH_LIMIT);
        if (expired == null || expired.isEmpty()) {
            return 0;
        }
        int processed = 0;
        for (InterruptTicketEntity ticket : expired) {
            try {
                approvalTicketService.processExpiredTicket(ticket.getId(), now);
                processed++;
            } catch (Exception e) {
                log.warn("interrupt_timeout_process_failed ticket_id={} err={}", ticket.getId(), e.getMessage());
            }
        }
        return processed;
    }
}
