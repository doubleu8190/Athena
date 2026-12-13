package com.athena.cli;

import com.athena.auth.service.AuthService;
import com.athena.auth.service.AuthService.BootstrapSuperAdminResult;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.knowledge.service.KnowledgeReindexService;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.service.OrgService;
import com.athena.security.model.AuthUser;
import com.athena.storage.ObjectStorageService;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.athena.web.DomainException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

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
    private KnowledgeReindexService knowledgeReindexService;

    @Autowired
    void setKnowledgeReindexService(KnowledgeReindexService service) {
        this.knowledgeReindexService = service;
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
                case "knowledge-reindex" -> runKnowledgeReindex(args);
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

    private int runKnowledgeReindex(ApplicationArguments args) {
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
        return 0;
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

        BootstrapSuperAdminResult result = authService.bootstrapSuperAdmin(email, password, displayName);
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
        FileMaintenanceOptions options = parseFileMaintenanceOptions(args);
        if (options == null) {
            return 2;
        }

        Instant cutoff = clock.instant().minusSeconds(options.retentionSeconds());
        MaintenanceCounters counters = new MaintenanceCounters();
        List<String> pendingCandidates = new ArrayList<>();
        List<String> pendingDeletes = new ArrayList<>();

        for (String prefix : FILE_OBJECT_PREFIXES) {
            scanPrefixObjects(prefix, options, cutoff, counters, pendingCandidates, pendingDeletes);
        }

        if (!pendingCandidates.isEmpty()) {
            processCandidateBatch(
                    pendingCandidates,
                    options.execute(),
                    counters,
                    pendingDeletes,
                    options.deleteBatchSize());
            pendingCandidates.clear();
        }
        if (options.execute() && !pendingDeletes.isEmpty()) {
            deletePending(pendingDeletes, counters);
            pendingDeletes.clear();
        }

        String mode = options.execute() ? "execute" : "dry-run";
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

    private FileMaintenanceOptions parseFileMaintenanceOptions(ApplicationArguments args) {
        boolean execute = hasFlag(args, "execute");
        boolean writersStopped = hasFlag(args, "confirm-all-writers-stopped");
        if (execute && !writersStopped) {
            err.println("error: --execute requires --confirm-all-writers-stopped");
            return null;
        }

        int retentionSeconds = parseIntOption(args, "retention-seconds", MIN_RETENTION_SECONDS);
        int pageSize = parseIntOption(args, "page-size", MAX_PAGE_SIZE);
        int deleteBatchSize = parseIntOption(args, "delete-batch-size", MAX_DELETE_BATCH_SIZE);

        if (retentionSeconds < MIN_RETENTION_SECONDS) {
            err.println("file_maintenance_grace_period_invalid");
            return null;
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            err.println("file_maintenance_page_size_invalid");
            return null;
        }
        if (deleteBatchSize < 1 || deleteBatchSize > MAX_DELETE_BATCH_SIZE) {
            err.println("file_maintenance_delete_batch_invalid");
            return null;
        }
        return new FileMaintenanceOptions(execute, retentionSeconds, pageSize, deleteBatchSize);
    }

    private void scanPrefixObjects(
            String prefix,
            FileMaintenanceOptions options,
            Instant cutoff,
            MaintenanceCounters counters,
            List<String> pendingCandidates,
            List<String> pendingDeletes) {
        String afterKey = null;
        while (true) {
            List<ObjectItem> items = objectStorageService.list(prefix, afterKey, options.pageSize());
            if (items == null || items.isEmpty()) {
                return;
            }
            for (ObjectItem item : items) {
                inspectObjectItem(item, options, cutoff, counters, pendingCandidates, pendingDeletes);
            }
            afterKey = items.get(items.size() - 1).objectKey();
            if (items.size() < options.pageSize()) {
                return;
            }
        }
    }

    private void inspectObjectItem(
            ObjectItem item,
            FileMaintenanceOptions options,
            Instant cutoff,
            MaintenanceCounters counters,
            List<String> pendingCandidates,
            List<String> pendingDeletes) {
        counters.examined++;
        // 仅回收最后修改时间早于或等于保留期阈值的对象，避开正在写入的新对象
        if (item.lastModified() == null || item.lastModified().isAfter(cutoff)) {
            return;
        }
        counters.candidates++;
        pendingCandidates.add(item.objectKey());
        if (pendingCandidates.size() >= options.deleteBatchSize()) {
            processCandidateBatch(
                    pendingCandidates,
                    options.execute(),
                    counters,
                    pendingDeletes,
                    options.deleteBatchSize());
            pendingCandidates.clear();
        }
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

    private record FileMaintenanceOptions(
            boolean execute, int retentionSeconds, int pageSize, int deleteBatchSize) {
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
