package com.athena.session.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.session.SessionPostgresTestSupport;
import com.athena.session.model.SessionModels.SessionCreateRequest;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
import com.athena.session.model.SessionModels.SessionUpdateRequest;
import com.athena.web.DomainException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.HttpStatus;

class SessionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void validationRules_workOffline() {
        SessionService service = new SessionService(null, null, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> service.create("  ", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("   ", null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_title_invalid");
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("bad\ntitle", null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_title_invalid");
        assertThatThrownBy(() -> service.create("u1", new SessionCreateRequest("ok", "   ", null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_not_found");

        assertThatThrownBy(() -> service.get("u1", "  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        assertThatThrownBy(() -> service.list("u1", 0, 10, null, false, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");
        assertThatThrownBy(() -> service.list("u1", 1, 10, "p1", true, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");
        assertThatThrownBy(() -> service.list("u1", 1, 10, "   ", false, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");
        assertThatThrownBy(() -> service.list("u1", 1, 10, null, false, "a".repeat(121)))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_session_filter");

        SessionUpdateRequest emptyReq = new SessionUpdateRequest(null, null);
        assertThatThrownBy(() -> service.update("u1", "sess_1", emptyReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_update_invalid");
    }

    @Test
    void sessionUpdateRequest_preservesJacksonThreeStateSemantics() throws Exception {
        var mapper = JacksonConfig.sharedSnakeCaseMapper();

        SessionUpdateRequest empty = mapper.readValue("{}", SessionUpdateRequest.class);
        assertThat(empty.title()).isNull();
        assertThat(empty.projectId()).isNull();
        assertThat(empty.hasAnyField()).isFalse();

        SessionUpdateRequest clearBoth =
                mapper.readValue("{\"title\":null,\"project_id\":null}", SessionUpdateRequest.class);
        assertThat(clearBoth.title()).isEqualTo(Optional.empty());
        assertThat(clearBoth.projectId()).isEqualTo(Optional.empty());
        assertThat(clearBoth.hasAnyField()).isTrue();

        SessionUpdateRequest partial =
                mapper.readValue("{\"title\":\"Renamed\"}", SessionUpdateRequest.class);
        assertThat(partial.title()).isEqualTo(Optional.of("Renamed"));
        assertThat(partial.projectId()).isNull();
        assertThat(partial.hasAnyField()).isTrue();
    }

    @Test
    void createGetAndList_handleProjectCheckFiltersAndEscapedSearchInPostgres() throws Exception {
        SessionPostgresTestSupport.withIsolatedSchema(
                "sess_read",
                NOW,
                ctx -> {
                    SessionService service = ctx.sessionService();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    SessionPostgresTestSupport.seedMember(ctx, "u1", NOW);
                    SessionPostgresTestSupport.seedProject(ctx, "p1", "u1", "Project 1", NOW);

                    assertThatThrownBy(
                                    () ->
                                            service.create(
                                                    "u1",
                                                    new SessionCreateRequest("ok", "p_missing", null)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_not_found");

                    SessionResponse bound =
                            service.create(
                                    "u1", new SessionCreateRequest("  100%_test\\q Chat  ", "p1", null));
                    assertThat(bound).isNotNull();
                    assertThat(bound.title()).isEqualTo("100%_test\\q Chat");
                    assertThat(bound.projectId()).isEqualTo("p1");

                    SessionResponse unbound =
                            service.create("u1", new SessionCreateRequest("Unbound Chat", null, null));
                    assertThat(unbound).isNotNull();

                    assertThatThrownBy(() -> service.get("u1", "sess_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");
                    assertThat(service.get("u1", bound.id()).title()).isEqualTo("100%_test\\q Chat");

                    SessionListResponse filtered =
                            service.list("u1", 1, 10, "p1", false, "100%_test\\q");
                    assertThat(filtered.total()).isEqualTo(1L);
                    assertThat(filtered.items()).hasSize(1);
                    assertThat(filtered.items().get(0).id()).isEqualTo(bound.id());

                    SessionListResponse unboundList = service.list("u1", 1, 10, null, true, "  ");
                    assertThat(unboundList.total()).isEqualTo(1L);
                    assertThat(unboundList.items().get(0).id()).isEqualTo(unbound.id());
                });
    }

    @Test
    void updateAndDelete_handleNoOpActiveRunConflictAndIdempotencyInPostgres() throws Exception {
        SessionPostgresTestSupport.withIsolatedSchema(
                "sess_write",
                NOW,
                ctx -> {
                    SessionService service = ctx.sessionService();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    SessionPostgresTestSupport.seedMember(ctx, "u1", NOW);
                    SessionPostgresTestSupport.seedProject(ctx, "p1", "u1", "Project 1", NOW);
                    SessionPostgresTestSupport.seedProject(ctx, "p2", "u1", "Project 2", NOW);

                    SessionResponse created =
                            service.create("u1", new SessionCreateRequest("Same", "p1", null));
                    assertThat(created).isNotNull();
                    String sid = created.id();

                    SessionUpdateRequest sameTitle = new SessionUpdateRequest(Optional.of("Same"), null);
                    assertThatThrownBy(() -> service.update("u1", "sess_missing", sameTitle))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");

                    SessionResponse noOp = service.update("u1", sid, sameTitle);
                    assertThat(noOp).isNotNull();
                    assertThat(noOp.title()).isEqualTo("Same");

                    SessionUpdateRequest missingProj = new SessionUpdateRequest(null, Optional.of("p_missing"));
                    assertThatThrownBy(() -> service.update("u1", sid, missingProj))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_not_found");

                    SessionUpdateRequest moveReq =
                            new SessionUpdateRequest(Optional.of("New Title"), Optional.of("p2"));
                    SessionResponse updated = service.update("u1", sid, moveReq);
                    assertThat(updated).isNotNull();
                    assertThat(updated.title()).isEqualTo("New Title");
                    assertThat(updated.projectId()).isEqualTo("p2");

                    SessionPostgresTestSupport.seedActiveRun(ctx, "run_active", sid, "u1", NOW);

                    SessionUpdateRequest blockedMove = new SessionUpdateRequest(null, Optional.of("p1"));
                    assertThatThrownBy(() -> service.update("u1", sid, blockedMove))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_has_active_run")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    assertThatThrownBy(() -> service.delete("u1", sid))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_has_active_run");

                    ctx.jdbc()
                            .update("UPDATE graph_runs SET status = 'COMPLETED' WHERE id = 'run_active'");

                    service.delete("u1", sid);
                    service.delete("u1", sid);

                    assertThatThrownBy(() -> service.get("u1", sid))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");

                    assertThatThrownBy(() -> service.delete("u1", "sess_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");
                });
    }

    @Test
    void projectShareLock_heldAcrossSessionInsertAndSerializedWithConcurrentProjectDelete()
            throws Exception {
        SessionPostgresTestSupport.withIsolatedSchema(
                "sess_lock",
                NOW,
                ctx -> {
                    SessionService service = ctx.sessionService();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    SessionPostgresTestSupport.seedMember(ctx, "u1", NOW);
                    SessionPostgresTestSupport.seedProject(ctx, "p1", "u1", "Project 1", NOW);

                    ctx.jdbc().execute(
                            "CREATE OR REPLACE FUNCTION assert_project_row_share_lock()"
                                    + " RETURNS trigger AS $$"
                                    + " DECLARE lock_count integer;"
                                    + " BEGIN"
                                    + "   IF NEW.project_id IS NOT NULL THEN"
                                    + "     SELECT COUNT(*) INTO lock_count FROM pg_locks"
                                    + "       WHERE pid = pg_backend_pid()"
                                    + "         AND relation = 'projects'::regclass"
                                    + "         AND mode = 'RowShareLock'"
                                    + "         AND granted = true;"
                                    + "     IF lock_count < 1 THEN"
                                    + "       RAISE EXCEPTION 'project_share_lock_released_early';"
                                    + "     END IF;"
                                    + "   END IF;"
                                    + "   RETURN NEW;"
                                    + " END;"
                                    + " $$ LANGUAGE plpgsql");
                    ctx.jdbc().execute(
                            "CREATE TRIGGER trg_assert_project_row_share_lock"
                                    + " BEFORE INSERT ON sessions"
                                    + " FOR EACH ROW EXECUTE FUNCTION assert_project_row_share_lock()");

                    SessionResponse firstBound =
                            service.create("u1", new SessionCreateRequest("Locked Insert", "p1", null));
                    assertThat(firstBound.projectId()).isEqualTo("p1");

                    CountDownLatch lockAcquired = new CountDownLatch(1);
                    CountDownLatch proceedDelete = new CountDownLatch(1);
                    ExecutorService pool = Executors.newFixedThreadPool(2);
                    try {
                        Future<?> deleteTx =
                                pool.submit(
                                        () -> {
                                            try (Connection conn = ctx.dataSource().getConnection()) {
                                                conn.setAutoCommit(false);
                                                try (PreparedStatement lockStmt =
                                                        conn.prepareStatement(
                                                                "SELECT id FROM projects"
                                                                        + " WHERE id = 'p1' FOR UPDATE")) {
                                                    lockStmt.executeQuery().close();
                                                }
                                                lockAcquired.countDown();
                                                assertThat(
                                                                proceedDelete.await(
                                                                        5, TimeUnit.SECONDS))
                                                        .isTrue();
                                                try (PreparedStatement delStmt =
                                                        conn.prepareStatement(
                                                                "UPDATE projects SET deleted_at = ?"
                                                                        + " WHERE id = 'p1'")) {
                                                    delStmt.setTimestamp(1, Timestamp.from(NOW));
                                                    delStmt.executeUpdate();
                                                }
                                                conn.commit();
                                            } catch (Exception e) {
                                                throw new RuntimeException(e);
                                            }
                                        });

                        assertThat(lockAcquired.await(5, TimeUnit.SECONDS)).isTrue();

                        Future<SessionResponse> bindTx =
                                pool.submit(
                                        () ->
                                                service.create(
                                                        "u1",
                                                        new SessionCreateRequest(
                                                                "Concurrent Bind", "p1", null)));

                        assertThatThrownBy(() -> bindTx.get(200, TimeUnit.MILLISECONDS))
                                .isInstanceOf(TimeoutException.class);

                        proceedDelete.countDown();
                        deleteTx.get(5, TimeUnit.SECONDS);

                        assertThatThrownBy(() -> bindTx.get(5, TimeUnit.SECONDS))
                                .isInstanceOf(ExecutionException.class)
                                .hasCauseInstanceOf(DomainException.class)
                                .cause()
                                .hasMessage("project_not_found");

                        Integer totalSessions =
                                ctx.jdbc().queryForObject("SELECT COUNT(*) FROM sessions", Integer.class);
                        assertThat(totalSessions).isEqualTo(1);
                    } finally {
                        proceedDelete.countDown();
                        pool.shutdownNow();
                    }
                });
    }

    @Test
    void setTitleIfEmpty_onlyPopulatesActiveNullTitleInPostgres() throws Exception {
        SessionPostgresTestSupport.withIsolatedSchema(
                "sess_title",
                NOW,
                ctx -> {
                    SessionService service = ctx.sessionService();
                    SessionPostgresTestSupport.seedMember(ctx, "u1", NOW);

                    SessionResponse untitled = service.create("u1", null);
                    assertThat(untitled.title()).isNull();

                    int firstUpdate =
                            ctx.sessionMapper().setTitleIfEmpty("u1", untitled.id(), "Auto Title");
                    assertThat(firstUpdate).isEqualTo(1);
                    assertThat(service.get("u1", untitled.id()).title()).isEqualTo("Auto Title");

                    int secondUpdate =
                            ctx.sessionMapper().setTitleIfEmpty("u1", untitled.id(), "Overwritten");
                    assertThat(secondUpdate).isZero();
                    assertThat(service.get("u1", untitled.id()).title()).isEqualTo("Auto Title");

                    SessionResponse deletedUntitled = service.create("u1", null);
                    service.delete("u1", deletedUntitled.id());
                    int deletedUpdate =
                            ctx.sessionMapper()
                                    .setTitleIfEmpty("u1", deletedUntitled.id(), "Should Skip");
                    assertThat(deletedUpdate).isZero();
                });
    }
}
