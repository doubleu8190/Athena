package com.athena.cli;

import com.athena.auth.service.AuthService;
import com.athena.auth.service.AuthService.BootstrapSuperAdminResult;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalModels.EvalRunResponse;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.worker.EvalTrialRunner;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.service.OrgService;
import com.athena.security.model.AuthUser;
import com.athena.security.model.UserRole;
import com.athena.storage.ObjectStorageService;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 离线运维 CLI 执行器（仅当传入 --athena.cli=&lt;subcommand&gt; 时激活）。
 *
 * <p>支持子命令：
 * <ul>
 *   <li>bootstrap-super-admin：创建或重置本地应急 super_admin 账号</li>
 *   <li>promote-admin：将已有活跃用户提权为 super_admin</li>
 *   <li>sync-feishu-org：离线触发飞书通讯录组织树原子同步</li>
 *   <li>file-maintenance：停写窗口内扫描并回收未被数据库引用的对象存储文件</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "athena.cli")
public class OpsCliRunner implements ApplicationRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(OpsCliRunner.class);

    static final int MIN_RETENTION_SECONDS = 86400;
    static final int MAX_PAGE_SIZE = 1000;
    static final int MAX_DELETE_BATCH_SIZE = 100;

    static final List<String> FILE_OBJECT_PREFIXES = List.of(
            "session-files/",
            "session-files-extracted/",
            "session-artifacts/",
            "skills/",
            "skill-logs/");

    private final AuthService authService;
    private final OrgService orgService;
    private final ObjectStorageService objectStorageService;
    private final SessionFileMapper sessionFileMapper;
    private final Clock clock;
    private final PrintStream out;
    private final PrintStream err;
    private final InputStream stdin;

    private volatile int exitCode = 0;
    private com.athena.knowledge.service.KnowledgeReindexService knowledgeReindexService;
    private EvalDatasetService evalDatasetService;
    private EvalRunService evalRunService;
    private EvalTrialMapper evalTrialMapper;
    private EvalTrialRunner evalTrialRunner;
    private UserMapper userMapper;

    @Autowired
    void setKnowledgeReindexService(com.athena.knowledge.service.KnowledgeReindexService service) {
        this.knowledgeReindexService = service;
    }

    @Autowired(required = false)
    void setEvalDependencies(
            EvalDatasetService evalDatasetService,
            EvalRunService evalRunService,
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            UserMapper userMapper) {
        this.evalDatasetService = evalDatasetService;
        this.evalRunService = evalRunService;
        this.evalTrialMapper = evalTrialMapper;
        this.evalTrialRunner = evalTrialRunner;
        this.userMapper = userMapper;
    }

    @Autowired
    public OpsCliRunner(
            AuthService authService,
            OrgService orgService,
            ObjectStorageService objectStorageService,
            SessionFileMapper sessionFileMapper,
            Clock clock) {
        this(
                authService,
                orgService,
                objectStorageService,
                sessionFileMapper,
                clock,
                System.out,
                System.err,
                System.in);
    }

    /**
     * 供单元测试注入时钟与标准流。
     */
    OpsCliRunner(
            AuthService authService,
            OrgService orgService,
            ObjectStorageService objectStorageService,
            SessionFileMapper sessionFileMapper,
            Clock clock,
            PrintStream out,
            PrintStream err,
            InputStream stdin) {
        this.authService = authService;
        this.orgService = orgService;
        this.objectStorageService = objectStorageService;
        this.sessionFileMapper = sessionFileMapper;
        this.clock = clock;
        this.out = out;
        this.err = err;
        this.stdin = stdin;
    }

    @Override
    public void run(ApplicationArguments args) {
        this.exitCode = execute(args);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    /**
     * 解析 --athena.cli 子命令并分派执行，返回进程退出码（0 表示成功，非 0 表示参数非法或执行失败）。
     */
    int execute(ApplicationArguments args) {
        String subcommand = singleOption(args, "athena.cli");
        if (subcommand == null || subcommand.isBlank()) {
            err.println("error: --athena.cli=<subcommand> is required");
            return 2;
        }
        try {
            return switch (subcommand.trim()) {
                case "bootstrap-super-admin" -> runBootstrapSuperAdmin(args);
                case "promote-admin" -> runPromoteAdmin(args);
                case "sync-feishu-org" -> runSyncFeishuOrg();
                case "file-maintenance" -> runFileMaintenance(args);
                case "knowledge-reindex" -> {
                    if (!hasFlag(args, "confirm-all-writers-stopped")) {
                        throw new IllegalArgumentException("knowledge_reindex_requires_writers_stopped");
                    }
                    String afterId = singleOption(args, "after-chunk-id");
                    int pageSize = parseIntOption(args, "page-size", 100);
                    if (hasFlag(args, "keywords-only")) {
                        knowledgeReindexService.refreshKeywords(afterId, pageSize, out);
                    } else {
                        knowledgeReindexService.rebuild(afterId, pageSize, out);
                    }
                    yield 0;
                }
                case "eval-run" -> runEval(args);
                default -> {
                    err.println("error: unknown cli subcommand: " + subcommand);
                    yield 2;
                }
            };
        } catch (DomainException e) {
            err.println(e.getCode());
            return 1;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        } catch (Exception e) {
            log.error("ops_cli_execution_failed subcommand={}", subcommand, e);
            err.println("cli_execution_failed: " + e.getClass().getSimpleName());
            return 1;
        }
    }

    private int runBootstrapSuperAdmin(ApplicationArguments args) throws IOException {
        String email = singleOption(args, "email");
        if (email == null || email.isBlank()) {
            err.println("error: --email is required");
            return 2;
        }
        String displayName = singleOption(args, "display-name");
        String password = resolvePassword(args);
        if (password == null || password.isEmpty()) {
            err.println(
                    "error: password is required via --password, --password-stdin, or ATHENA_SUPER_ADMIN_PASSWORD");
            return 2;
        }
        // 在调用认证服务前执行本地强密码长度校验（>=12 位且 <=128 位）
        if (password.length() < AuthService.MIN_PASSWORD_LENGTH
                || password.length() > AuthService.MAX_PASSWORD_LENGTH) {
            err.println("password_invalid: must be 12..128 characters");
            return 1;
        }

        BootstrapSuperAdminResult result =
                authService.bootstrapSuperAdmin(email, password, displayName);
        String action = result.created() ? "super_admin_created" : "super_admin_reset";
        out.printf("%s user_id=%s email=%s%n", action, result.user().id(), result.user().email());
        return 0;
    }

    private int runPromoteAdmin(ApplicationArguments args) {
        String email = singleOption(args, "email");
        String userId = singleOption(args, "user-id");
        if ((email == null || email.isBlank()) && (userId == null || userId.isBlank())) {
            err.println("error: --email or --user-id is required");
            return 2;
        }
        AuthUser promoted = authService.promoteAdmin(email, userId);
        out.printf("admin_promoted user_id=%s email=%s%n", promoted.id(), promoted.email());
        return 0;
    }

    private int runSyncFeishuOrg() {
        FeishuSyncResponse summary = orgService.syncFromFeishuSystem();
        out.printf(
                "feishu_org_sync_completed departments_upserted=%d departments_archived=%d "
                        + "users_upserted=%d users_disabled=%d sessions_revoked=%d%n",
                summary.departmentsUpserted(),
                summary.departmentsArchived(),
                summary.usersUpserted(),
                summary.usersDisabled(),
                summary.sessionsRevoked());
        return 0;
    }

    private int runFileMaintenance(ApplicationArguments args) {
        boolean execute = hasFlag(args, "execute");
        boolean writersStopped = hasFlag(args, "confirm-all-writers-stopped");
        if (execute && !writersStopped) {
            err.println("error: --execute requires --confirm-all-writers-stopped");
            return 2;
        }

        int retentionSeconds = parseIntOption(args, "retention-seconds", MIN_RETENTION_SECONDS);
        int pageSize = parseIntOption(args, "page-size", MAX_PAGE_SIZE);
        int deleteBatchSize = parseIntOption(args, "delete-batch-size", MAX_DELETE_BATCH_SIZE);

        if (retentionSeconds < MIN_RETENTION_SECONDS) {
            err.println("file_maintenance_grace_period_invalid");
            return 2;
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            err.println("file_maintenance_page_size_invalid");
            return 2;
        }
        if (deleteBatchSize < 1 || deleteBatchSize > MAX_DELETE_BATCH_SIZE) {
            err.println("file_maintenance_delete_batch_invalid");
            return 2;
        }

        Instant cutoff = clock.instant().minusSeconds(retentionSeconds);
        MaintenanceCounters counters = new MaintenanceCounters();
        List<String> pendingCandidates = new ArrayList<>();
        List<String> pendingDeletes = new ArrayList<>();

        for (String prefix : FILE_OBJECT_PREFIXES) {
            String afterKey = null;
            while (true) {
                List<ObjectItem> items = objectStorageService.list(prefix, afterKey, pageSize);
                if (items == null || items.isEmpty()) {
                    break;
                }
                for (ObjectItem item : items) {
                    counters.examined++;
                    // 仅回收最后修改时间早于或等于保留期阈值的对象，避开正在写入的新对象
                    if (item.lastModified() == null || item.lastModified().isAfter(cutoff)) {
                        continue;
                    }
                    counters.candidates++;
                    pendingCandidates.add(item.objectKey());
                    if (pendingCandidates.size() >= deleteBatchSize) {
                        processCandidateBatch(
                                pendingCandidates, execute, counters, pendingDeletes, deleteBatchSize);
                        pendingCandidates.clear();
                    }
                }
                afterKey = items.get(items.size() - 1).objectKey();
                if (items.size() < pageSize) {
                    break;
                }
            }
        }

        if (!pendingCandidates.isEmpty()) {
            processCandidateBatch(
                    pendingCandidates, execute, counters, pendingDeletes, deleteBatchSize);
            pendingCandidates.clear();
        }
        if (execute && !pendingDeletes.isEmpty()) {
            deletePending(pendingDeletes, counters);
            pendingDeletes.clear();
        }

        String mode = execute ? "execute" : "dry-run";
        out.printf(
                "{\"mode\":\"%s\",\"examined_count\":%d,\"candidate_count\":%d,"
                        + "\"referenced_count\":%d,\"eligible_count\":%d,"
                        + "\"deleted_count\":%d,\"failed_count\":%d}%n",
                mode,
                counters.examined,
                counters.candidates,
                counters.referenced,
                counters.eligible,
                counters.deleted,
                counters.failed);
        return counters.failed > 0 ? 1 : 0;
    }

    private void processCandidateBatch(
            List<String> candidateKeys,
            boolean execute,
            MaintenanceCounters counters,
            List<String> pendingDeletes,
            int deleteBatchSize) {
        Set<String> referencedSet = new HashSet<>();
        try {
            List<String> found = sessionFileMapper.findReferencedObjectKeys(candidateKeys);
            if (found != null) {
                referencedSet.addAll(found);
            }
        } catch (Exception e) {
            // 批量引用查询失败时保守跳过整批删除，计入失败数以防误删活跃文件
            log.warn("file_maintenance_reference_query_failed count={}", candidateKeys.size(), e);
            counters.failed += candidateKeys.size();
            return;
        }

        for (String key : candidateKeys) {
            if (referencedSet.contains(key)) {
                counters.referenced++;
                continue;
            }
            counters.eligible++;
            if (execute) {
                pendingDeletes.add(key);
            }
        }

        if (!execute) {
            return;
        }
        while (pendingDeletes.size() >= deleteBatchSize) {
            List<String> batch = new ArrayList<>(pendingDeletes.subList(0, deleteBatchSize));
            pendingDeletes.subList(0, deleteBatchSize).clear();
            deletePending(batch, counters);
        }
    }

    private void deletePending(List<String> objectKeys, MaintenanceCounters counters) {
        for (String key : objectKeys) {
            try {
                objectStorageService.delete(key);
                counters.deleted++;
            } catch (Exception e) {
                counters.failed++;
                log.warn("file_maintenance_delete_failed exception_type={}", e.getClass().getSimpleName());
            }
        }
    }

    private String resolvePassword(ApplicationArguments args) throws IOException {
        if (hasFlag(args, "password-stdin")) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
            String line = reader.readLine();
            return line != null ? line.replaceAll("[\r\n]+$", "") : "";
        }
        String optionPassword = singleOption(args, "password");
        if (optionPassword != null) {
            return optionPassword;
        }
        String envPassword = System.getenv("ATHENA_SUPER_ADMIN_PASSWORD");
        if (envPassword != null && !envPassword.isEmpty()) {
            return envPassword;
        }
        return null;
    }

    private static String singleOption(ApplicationArguments args, String name) {
        if (!args.containsOption(name)) {
            return null;
        }
        List<String> values = args.getOptionValues(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.get(values.size() - 1);
    }

    private static boolean hasFlag(ApplicationArguments args, String name) {
        if (!args.containsOption(name)) {
            return false;
        }
        List<String> values = args.getOptionValues(name);
        if (values == null || values.isEmpty()) {
            return true;
        }
        String last = values.get(values.size() - 1);
        return last == null || last.isEmpty() || "true".equalsIgnoreCase(last);
    }

    private static int parseIntOption(ApplicationArguments args, String name, int defaultValue) {
        String raw = singleOption(args, name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid integer option --" + name + ": " + raw);
        }
    }

    private int runEval(ApplicationArguments args) throws IOException {
        if (evalDatasetService == null
                || evalRunService == null
                || evalTrialMapper == null
                || evalTrialRunner == null) {
            err.println("error: eval components are not initialized");
            return 2;
        }
        String datasetSlug = singleOption(args, "dataset");
        if (datasetSlug == null || datasetSlug.isBlank()) {
            throw new IllegalArgumentException("--dataset=<slug> is required");
        }
        String versionOpt = singleOption(args, "version");
        Integer versionNo = null;
        if (versionOpt != null && !versionOpt.isBlank() && !"latest".equalsIgnoreCase(versionOpt)) {
            versionNo = Integer.parseInt(versionOpt.trim());
        }
        int trials = parseIntOption(args, "trials", 1);
        String modelProfileId = singleOption(args, "model-profile");
        String judgeModelProfileId = singleOption(args, "judge-model-profile");
        String runName = singleOption(args, "name");
        String reportOut = singleOption(args, "report-out");
        String gateStr = singleOption(args, "gate-pass-rate");
        Double gatePassRate =
                gateStr != null && !gateStr.isBlank() ? Double.parseDouble(gateStr.trim()) : null;

        String actorId = singleOption(args, "actor-id");
        if (actorId == null || actorId.isBlank()) {
            if (userMapper == null) {
                throw new IllegalArgumentException("--actor-id is required");
            }
            UserEntity admin =
                    userMapper.selectOne(
                            new LambdaQueryWrapper<UserEntity>()
                                    .eq(UserEntity::getRole, UserRole.SUPER_ADMIN.value())
                                    .eq(UserEntity::getStatus, "active")
                                    .last("LIMIT 1"));
            if (admin == null) {
                throw new IllegalArgumentException("no active super_admin found; pass --actor-id");
            }
            actorId = admin.getId();
        }

        EvalDatasetEntity dataset = evalDatasetService.requireDatasetBySlug(datasetSlug);
        Map<String, Object> targetConfig = new HashMap<>();
        if (modelProfileId != null && !modelProfileId.isBlank()) {
            targetConfig.put("model_profile_id", modelProfileId.trim());
        }
        Map<String, Object> judgeConfig = new HashMap<>();
        if (judgeModelProfileId != null && !judgeModelProfileId.isBlank()) {
            judgeConfig.put("model_profile_id", judgeModelProfileId.trim());
        }

        EvalRunResponse created =
                evalRunService.createRunForActor(
                        actorId,
                        new EvalRunCreateRequest(
                                dataset.getId(),
                                null,
                                runName != null ? runName : "CLI " + dataset.getSlug(),
                                null,
                                targetConfig,
                                judgeConfig,
                                trials,
                                1,
                                Map.of(),
                                singleOption(args, "git-commit")),
                        "cli",
                        versionNo);

        List<EvalTrialEntity> pending =
                evalTrialMapper.selectList(
                        new LambdaQueryWrapper<EvalTrialEntity>()
                                .eq(EvalTrialEntity::getEvalRunId, created.id())
                                .orderByAsc(EvalTrialEntity::getCreatedAt)
                                .orderByAsc(EvalTrialEntity::getId));
        for (EvalTrialEntity t : pending) {
            t.setStatus("RUNNING");
            evalTrialMapper.updateById(t);
            evalTrialRunner.executeTrial(t);
        }

        EvalRunEntity finished = evalRunService.requireRun(created.id());
        Map<String, Object> metrics =
                finished.getSummaryMetricsJson() != null
                        ? finished.getSummaryMetricsJson()
                        : Map.of();
        double passRate =
                metrics.get("pass_rate") instanceof Number n ? n.doubleValue() : 0.0;

        out.println("eval_run_id=" + finished.getId());
        out.println("status=" + finished.getStatus());
        out.println("pass_rate=" + passRate);
        out.println("metrics=" + JacksonConfig.sharedSnakeCaseMapper().writeValueAsString(metrics));

        if (reportOut != null && !reportOut.isBlank()) {
            Path dir = Path.of(reportOut.trim());
            Files.createDirectories(dir);
            Files.writeString(
                    dir.resolve("summary.json"),
                    JacksonConfig.sharedSnakeCaseMapper()
                            .writerWithDefaultPrettyPrinter()
                            .writeValueAsString(EvalRunResponse.fromEntity(finished)),
                    StandardCharsets.UTF_8);
            String md =
                    "# Eval Report: "
                            + finished.getName()
                            + "\n\n- Run ID: `"
                            + finished.getId()
                            + "`\n- Status: `"
                            + finished.getStatus()
                            + "`\n- Pass Rate: `"
                            + passRate
                            + "`\n";
            Files.writeString(dir.resolve("summary.md"), md, StandardCharsets.UTF_8);
        }

        if (!"COMPLETED".equals(finished.getStatus())) {
            return 2;
        }
        if (gatePassRate != null && passRate < gatePassRate) {
            err.println(
                    "eval_gate_failed: pass_rate=" + passRate + " < gate=" + gatePassRate);
            return 1;
        }
        return 0;
    }

    private static final class MaintenanceCounters {
        int examined;
        int candidates;
        int referenced;
        int eligible;
        int deleted;
        int failed;
    }
}
