package com.athena.project.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.PatchField;
import com.athena.config.JacksonConfig;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.project.ProjectPostgresTestSupport;
import com.athena.project.ProjectPostgresTestSupport.RecordedDeletionEvent;
import com.athena.project.model.ProjectModels.ProjectCreateRequest;
import com.athena.project.model.ProjectModels.ProjectListResponse;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;

class ProjectServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void createListAndUpdateRejectInvalidInputsOffline() {
        ProjectService offlineService =
                new ProjectService(
                        null, null, Clock.fixed(NOW, ZoneOffset.UTC), event -> {}, null);

        assertThatThrownBy(
                        () -> offlineService.create(
                                "  ", new ProjectCreateRequest("P", null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("   ", null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_name_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("bad\nname", null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_name_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("OK", "bad\ndesc", null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_description_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("OK", "a".repeat(501), null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_description_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1",
                                new ProjectCreateRequest("OK", null, "bad\u0000inst", null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_instructions_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1",
                                new ProjectCreateRequest("OK", null, "a".repeat(8001), null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_instructions_invalid");

        List<String> tooManySkills = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooManySkills.add("sk_" + i);
        }
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("OK", null, null, tooManySkills)))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_default_skill_ids_invalid");
        assertThatThrownBy(
                        () -> offlineService.create(
                                "u1", new ProjectCreateRequest("OK", null, null, List.of("  "))))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_default_skill_ids_invalid");

        assertThatThrownBy(() -> offlineService.list("u1", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");

        ProjectUpdateRequest emptyReq = new ProjectUpdateRequest(
                PatchField.absent(), PatchField.absent(), PatchField.absent(), PatchField.absent());
        assertThatThrownBy(() -> offlineService.update("u1", "p1", emptyReq))
                .isInstanceOf(DomainException.class)
                .hasMessage("project_update_invalid");
    }

    @Test
    void projectUpdateRequest_preservesJacksonThreeStateSemantics() throws Exception {
        var mapper = JacksonConfig.sharedSnakeCaseMapper();

        ProjectUpdateRequest empty = mapper.readValue("{}", ProjectUpdateRequest.class);
        assertThat(empty.name()).isEqualTo(PatchField.absent());
        assertThat(empty.description()).isEqualTo(PatchField.absent());
        assertThat(empty.instructions()).isEqualTo(PatchField.absent());
        assertThat(empty.defaultSkillIds()).isEqualTo(PatchField.absent());
        assertThat(empty.hasAnyField()).isFalse();

        ProjectUpdateRequest clearDesc =
                mapper.readValue(
                        "{\"description\":null,\"default_skill_ids\":[\"sk_1\"]}",
                        ProjectUpdateRequest.class);
        assertThat(clearDesc.name()).isEqualTo(PatchField.absent());
        assertThat(clearDesc.description()).isEqualTo(PatchField.cleared());
        assertThat(clearDesc.instructions()).isEqualTo(PatchField.absent());
        assertThat(clearDesc.defaultSkillIds()).isEqualTo(PatchField.of(List.of("sk_1")));
        assertThat(clearDesc.hasAnyField()).isTrue();
    }

    @Test
    void createGetListAndUpdateOnRealPostgres() throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchema(
                "proj_crud",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx, "u1", NOW.minusSeconds(60));

                    assertThatThrownBy(() -> ctx.projectService().get("u1", "p_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_not_found");

                    ProjectResponse created =
                            ctx.projectService()
                                    .create(
                                            "u1",
                                            new ProjectCreateRequest(
                                                    "  My Project  ",
                                                    "  Desc  ",
                                                    "Line1\nLine2",
                                                    List.of("sk_1", "sk_1", "sk_2")));
                    assertThat(created.name()).isEqualTo("My Project");
                    assertThat(created.description()).isEqualTo("Desc");
                    assertThat(created.instructions()).isEqualTo("Line1\nLine2");
                    assertThat(created.defaultSkillIds()).containsExactly("sk_1", "sk_2");

                    assertThat(ctx.projectService().get("u1", created.id()).name())
                            .isEqualTo("My Project");

                    ProjectListResponse list = ctx.projectService().list("u1", 1, 10);
                    assertThat(list.total()).isEqualTo(1L);
                    assertThat(list.items()).hasSize(1);

                    ProjectUpdateRequest req =
                            new ProjectUpdateRequest(
                                    PatchField.of("Beta"),
                                    PatchField.of("  "),
                                    PatchField.of("New inst"),
                                    PatchField.of(List.of("sk_9")));

                    assertThatThrownBy(
                                    () -> ctx.projectService().update("u1", "p_missing", req))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_not_found");

                    ProjectResponse updated =
                            ctx.projectService().update("u1", created.id(), req);
                    assertThat(updated.name()).isEqualTo("Beta");
                    assertThat(updated.description()).isNull();
                    assertThat(updated.instructions()).isEqualTo("New inst");
                    assertThat(updated.defaultSkillIds()).containsExactly("sk_9");
                });
    }

    @Test
    void deleteHandlesNotFoundConflictsIdempotencyKnowledgeCleanupAndEventDispatch()
            throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchema(
                "proj_delete",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx, "u1", NOW.minusSeconds(120));

                    assertThatThrownBy(() -> ctx.projectService().delete("u1", "p_missing", false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_not_found");

                    ProjectResponse active =
                            ctx.projectService()
                                    .create(
                                            "u1",
                                            new ProjectCreateRequest(
                                                    "Active", null, null, List.of("sk_1")));
                    ProjectPostgresTestSupport.seedSession(
                            ctx, "sess_bound", "u1", active.id(), NOW.minusSeconds(60));
                    ProjectPostgresTestSupport.seedKnowledgeBaseBinding(
                            ctx, "kb_1", active.id(), "u1", NOW.minusSeconds(60));

                    // detachSessions=false with existing session -> 409 project_has_sessions
                    assertThatThrownBy(() -> ctx.projectService().delete("u1", active.id(), false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_has_sessions")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    // detachSessions=true with active run -> 409 session_has_active_run
                    ProjectPostgresTestSupport.seedActiveRun(
                            ctx, "run_active", "sess_bound", "u1", NOW.minusSeconds(30));
                    assertThatThrownBy(() -> ctx.projectService().delete("u1", active.id(), true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_has_active_run")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ctx.eventRecorder().events()).isEmpty();

                    // Finish run -> detachSessions=true succeeds, detaches session, clears KB
                    // bindings, publishes ProjectDeletedEvent inside transaction
                    ctx.jdbc().update(
                            "UPDATE graph_runs SET status = 'COMPLETED' WHERE id = 'run_active'");
                    ctx.projectService().delete("u1", active.id(), true);

                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT project_id FROM sessions WHERE id = ?",
                                            String.class,
                                            "sess_bound"))
                            .isNull();
                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM project_knowledge_bases"
                                                    + " WHERE project_id = ?",
                                            Long.class,
                                            active.id()))
                            .isZero();
                    assertThat(ctx.eventRecorder().events()).hasSize(1);
                    RecordedDeletionEvent recorded = ctx.eventRecorder().events().get(0);
                    assertThat(recorded.event().ownerId()).isEqualTo("u1");
                    assertThat(recorded.event().projectId()).isEqualTo(active.id());
                    assertThat(recorded.activeTransaction()).isTrue();

                    // Repeat soft delete is idempotent and does not re-publish event
                    ctx.projectService().delete("u1", active.id(), false);
                    assertThat(ctx.eventRecorder().events()).hasSize(1);
                });
    }

    @Test
    void deleteCommitsProductionListenerMemoryCleanupAndPreservesPersonalMemories()
            throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchemaAndQdrant(
                "proj_mem_commit",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx.pg(), "u1", NOW.minusSeconds(120));
                    ProjectResponse targetProject =
                            ctx.pg().projectService()
                                    .create(
                                            "u1",
                                            new ProjectCreateRequest("Target", null, null, null));
                    ProjectResponse otherProject =
                            ctx.pg().projectService()
                                    .create(
                                            "u1",
                                            new ProjectCreateRequest("Other", null, null, null));

                    ProjectPostgresTestSupport.seedMemory(
                            ctx,
                            "umem_proj_target",
                            "u1",
                            "project",
                            targetProject.id(),
                            "Target project memory",
                            NOW.minusSeconds(60));
                    ProjectPostgresTestSupport.seedMemory(
                            ctx,
                            "umem_proj_other",
                            "u1",
                            "project",
                            otherProject.id(),
                            "Other project memory",
                            NOW.minusSeconds(60));
                    ProjectPostgresTestSupport.seedMemory(
                            ctx,
                            "umem_personal",
                            "u1",
                            "personal",
                            null,
                            "Personal memory",
                            NOW.minusSeconds(60));

                    assertThat(ProjectPostgresTestSupport.listQdrantMemoryIds(ctx.qdrantClient()))
                            .containsExactlyInAnyOrder(
                                    "umem_proj_target", "umem_proj_other", "umem_personal");

                    ctx.pg().projectService().delete("u1", targetProject.id(), false);

                    // Target project memory removed in PostgreSQL; other project & personal kept
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM user_memories WHERE id = ?",
                                            Long.class,
                                            "umem_proj_target"))
                            .isZero();
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM user_memories WHERE id = ?",
                                            Long.class,
                                            "umem_proj_other"))
                            .isEqualTo(1L);
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM user_memories WHERE id = ?",
                                            Long.class,
                                            "umem_personal"))
                            .isEqualTo(1L);

                    // After-commit async Qdrant deletion removes only target project vectors
                    awaitCondition(
                            () ->
                                    !ProjectPostgresTestSupport.listQdrantMemoryIds(
                                                    ctx.qdrantClient())
                                            .contains("umem_proj_target"),
                            5_000L);
                    Set<String> remainingVectors =
                            ProjectPostgresTestSupport.listQdrantMemoryIds(ctx.qdrantClient());
                    assertThat(remainingVectors)
                            .containsExactlyInAnyOrder("umem_proj_other", "umem_personal");
                });
    }

    @Test
    void deleteRollbackPreservesProjectMemoriesInPostgresAndQdrant() throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchemaAndQdrant(
                "proj_mem_rollback",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx.pg(), "u1", NOW.minusSeconds(120));
                    ProjectResponse targetProject =
                            ctx.pg().projectService()
                                    .create(
                                            "u1",
                                            new ProjectCreateRequest("Rollback", null, null, null));

                    ProjectPostgresTestSupport.seedMemory(
                            ctx,
                            "umem_proj_rb",
                            "u1",
                            "project",
                            targetProject.id(),
                            "Rollback project memory",
                            NOW.minusSeconds(60));
                    ProjectPostgresTestSupport.seedMemory(
                            ctx,
                            "umem_personal_rb",
                            "u1",
                            "personal",
                            null,
                            "Rollback personal memory",
                            NOW.minusSeconds(60));

                    // Upsert a sentinel point to deterministically drain FIFO writeExecutor later
                    float[] barrierVector = new float[ctx.vectorDimensions()];
                    Arrays.fill(barrierVector, 0.2f);
                    ctx.qdrantClient()
                            .upsert(
                                    new MemoryPoint(
                                            "umem_drain_barrier",
                                            "u1",
                                            "personal",
                                            null,
                                            "fact",
                                            false,
                                            "drain barrier",
                                            barrierVector));

                    // Fail the soft-delete UPDATE on projects AFTER MemoryService.onProjectDeleted
                    ctx.pg().jdbc().execute(
                            "CREATE OR REPLACE FUNCTION fail_project_soft_delete() "
                                    + "RETURNS trigger AS $$ "
                                    + "BEGIN "
                                    + "  IF NEW.deleted_at IS NOT NULL THEN "
                                    + "    RAISE EXCEPTION 'simulated_project_soft_delete_failure';"
                                    + "  END IF; "
                                    + "  RETURN NEW; "
                                    + "END; $$ LANGUAGE plpgsql");
                    ctx.pg().jdbc().execute(
                            "CREATE TRIGGER trg_fail_project_soft_delete "
                                    + "BEFORE UPDATE ON projects "
                                    + "FOR EACH ROW EXECUTE FUNCTION fail_project_soft_delete()");

                    assertThatThrownBy(
                                    () ->
                                            ctx.pg().projectService()
                                                    .delete("u1", targetProject.id(), false))
                            .isInstanceOf(DataAccessException.class)
                            .hasStackTraceContaining("simulated_project_soft_delete_failure");

                    // Event was published and listener ran before the trigger rolled back the tx
                    assertThat(ctx.pg().eventRecorder().events()).hasSize(1);

                    // Drain single-threaded writeExecutor via sentinel deletion
                    ctx.memoryIndexService().deleteMemoryAsync("umem_drain_barrier");
                    awaitCondition(
                            () ->
                                    !ProjectPostgresTestSupport.listQdrantMemoryIds(
                                                    ctx.qdrantClient())
                                            .contains("umem_drain_barrier"),
                            5_000L);

                    // PostgreSQL project row and both memory rows are preserved after rollback
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT deleted_at FROM projects WHERE id = ?",
                                            Object.class,
                                            targetProject.id()))
                            .isNull();
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM user_memories WHERE id = ?",
                                            Long.class,
                                            "umem_proj_rb"))
                            .isEqualTo(1L);
                    assertThat(
                                    ctx.pg().jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM user_memories WHERE id = ?",
                                            Long.class,
                                            "umem_personal_rb"))
                            .isEqualTo(1L);

                    // Qdrant vectors are also preserved because afterCommit never fired
                    Set<String> remainingVectors =
                            ProjectPostgresTestSupport.listQdrantMemoryIds(ctx.qdrantClient());
                    assertThat(remainingVectors)
                            .containsExactlyInAnyOrder("umem_proj_rb", "umem_personal_rb");
                });
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                break;
            }
            Thread.sleep(50L);
        }
    }
}
