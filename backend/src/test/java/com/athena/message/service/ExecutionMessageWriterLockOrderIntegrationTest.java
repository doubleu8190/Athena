package com.athena.message.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.message.enums.ExecutionMessageRole;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ExecutionMessageWriterLockOrderIntegrationTest {

    @Test
    void concurrentSessionRowLockAndMessageInsertCompleteWithoutDeadlock() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "msg_writer_lock_order",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_lock",
                            "s1",
                            "u1",
                            RunStatus.RUNNING,
                            now);
                    CountDownLatch firstStarted = new CountDownLatch(1);
                    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
                        Future<?> first = threads.submit(() -> {
                            firstStarted.countDown();
                            ctx.transactionTemplate().executeWithoutResult(status -> ctx.executionMessageWriter()
                                    .writeParts(
                                            null,
                                            "s1",
                                            "run_lock",
                                            ExecutionMessageRole.ASSISTANT,
                                            List.of(),
                                            null,
                                            null,
                                            now));
                        });
                        ctx.transactionTemplate().executeWithoutResult(status -> {
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT id FROM sessions WHERE id = ? FOR UPDATE",
                                            String.class,
                                            "s1");
                            try {
                                assertTrue(firstStarted.await(2, TimeUnit.SECONDS));
                                Thread.sleep(200);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                            ctx.executionMessageWriter()
                                    .writeText(
                                            "s1",
                                            "run_lock",
                                            ExecutionMessageRole.USER,
                                            "second",
                                            now);
                        });
                        first.get(5, TimeUnit.SECONDS);
                    }
                    assertEquals(
                            2,
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM execution_messages"
                                                    + " WHERE session_id = 's1' AND run_id = 'run_lock'",
                                            Integer.class));
                    assertEquals(
                            List.of(1L, 2L),
                            ctx.jdbc()
                                    .queryForList(
                                            "SELECT sequence FROM execution_messages"
                                                    + " WHERE session_id = 's1' ORDER BY sequence",
                                            Long.class));
                });
    }
}
