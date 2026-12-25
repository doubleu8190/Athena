package com.athena.tool.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.common.enums.SecretPurpose;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.ToolIntegrationTestSupport.PgToolGovernanceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;

class ApprovalSummaryTemplateGenerationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ENDPOINT = "/api/v1/admin/tools/%s/generate-approval-summary-template";
    private static final String VALID_TEMPLATE =
            "向 [(${fmt(args['payee'])})] 发起 [(${fmt(args['amount'])})] 元付款";

    private record Reply(int status, String body, long delayMillis) {
    }

    private static final class StubOpenAi implements AutoCloseable {

        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
        private final List<String> requestBodies =
                Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger requestCount = new AtomicInteger();

        private StubOpenAi() throws IOException {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try {
                requestCount.incrementAndGet();
                requestBodies.add(
                        new String(
                                exchange.getRequestBody().readAllBytes(),
                                StandardCharsets.UTF_8));
                Reply reply = replies.poll();
                if (reply == null) {
                    reply =
                            new Reply(
                                    500,
                                    "{\"error\":{\"message\":\"unexpected request\"}}",
                                    0);
                }
                if (reply.delayMillis() > 0) {
                    Thread.sleep(reply.delayMillis());
                }
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 客户端超时主动断开连接
            } finally {
                exchange.close();
            }
        }

        private void enqueueContent(String content) throws IOException {
            ObjectNode root = JSON.createObjectNode();
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("finish_reason", "stop");
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.put("content", content);
            ObjectNode usage = root.putObject("usage");
            usage.put("prompt_tokens", 10);
            usage.put("completion_tokens", 10);
            usage.put("total_tokens", 20);
            replies.add(new Reply(200, JSON.writeValueAsString(root), 0));
        }

        private void enqueueUpstreamError(int status, String body) {
            replies.add(new Reply(status, body, 0));
        }

        private void enqueueDelayedContent(long delayMillis, String content) throws IOException {
            ObjectNode root = JSON.createObjectNode();
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("finish_reason", "stop");
            choice.putObject("message").put("role", "assistant").put("content", content);
            root.putObject("usage")
                    .put("prompt_tokens", 10)
                    .put("completion_tokens", 10)
                    .put("total_tokens", 20);
            replies.add(new Reply(200, JSON.writeValueAsString(root), delayMillis));
        }

        private int requestCount() {
            return requestCount.get();
        }

        private JsonNode requestJson(int index) throws IOException {
            return JSON.readTree(requestBodies.get(index));
        }

        private String baseUrl() {
            return "http://localhost:" + server.getAddress().getPort() + "/v1";
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static void seedServer(PgToolGovernanceContext ctx, String id, String creatorId) {
        McpServerEntity server = new McpServerEntity();
        server.setId(id);
        server.setName("CRM " + id);
        server.setTransport(McpTransport.STREAMABLE_HTTP);
        server.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/" + id));
        server.setVisibilityScope(VisibilityScope.COMPANY);
        server.setEnabled(true);
        server.setCreatedBy(creatorId);
        server.setCreatedAt(ctx.clock().instant());
        server.setUpdatedAt(ctx.clock().instant());
        ctx.mcpServerMapper().insert(server);
    }

    private static McpToolEntity seedTool(
            PgToolGovernanceContext ctx,
            String id,
            String serverId,
            String description,
            Map<String, Object> inputSchema) {
        McpToolEntity tool = new McpToolEntity();
        tool.setId(id);
        tool.setServerId(serverId);
        tool.setRemoteName("pay_invoice_" + id);
        tool.setFunctionName("mcp__" + id);
        tool.setDescription(description);
        tool.setInputSchema(inputSchema);
        tool.setOutputSchema(Map.of("type", "object"));
        tool.setRequiresApproval(false);
        tool.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
        tool.setCreatedAt(ctx.clock().instant());
        ctx.mcpToolMapper().insert(tool);
        return tool;
    }

    private static Map<String, Object> paymentSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(
                "payee",
                new LinkedHashMap<>(
                        Map.of("type", "string", "description", "收款人姓名")));
        properties.put(
                "amount",
                new LinkedHashMap<>(
                        Map.of("type", "number", "description", "付款金额")));
        properties.put(
                "urgent",
                new LinkedHashMap<>(
                        Map.of("type", "boolean", "description", "是否加急")));
        properties.put(
                "currency",
                new LinkedHashMap<>(
                        Map.of(
                                "type",
                                "string",
                                "enum",
                                List.of("CNY", "USD"),
                                "description",
                                "币种")));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("payee", "amount"));
        return schema;
    }

    private static void seedDefaultModel(
            PgToolGovernanceContext ctx,
            AuthContext admin,
            String baseUrl,
            int requestTimeoutSeconds) {
        SecretCipher.SealedSecrets sealed =
                ToolIntegrationTestSupport.testSecretCipher()
                        .seal(
                                "llmprov_gen",
                                SecretPurpose.LLM_PROVIDER_API_KEY,
                                Map.of("api_key", "sk-test-secret-key"));
        java.sql.Timestamp ts = java.sql.Timestamp.from(ctx.clock().instant());
        ctx.jdbc()
                .update(
                        "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                + " api_key_ciphertext, api_key_nonce,"
                                + " api_key_encryption_key_version, enabled, created_at,"
                                + " updated_at)"
                                + " VALUES ('llmprov_gen', '审批摘要生成供应商', 'standard_openai', ?, ?, ?, ?,"
                                + " true, ?, ?) ON CONFLICT (id) DO UPDATE SET base_url ="
                                + " EXCLUDED.base_url",
                        baseUrl,
                        sealed.ciphertext(),
                        sealed.nonce(),
                        sealed.keyVersion(),
                        ts,
                        ts);
        ModelProfileCreateRequest request =
                new ModelProfileCreateRequest(
                        "llmprov_gen",
                        "审批摘要生成模型",
                        "chat_completions",
                        "gpt-4o-mini",
                        128_000,
                        TokenizerEncoding.O200K_BASE,
                        true,
                        true,
                        false,
                        4096,
                        requestTimeoutSeconds,
                        requestTimeoutSeconds,
                        4,
                        null,
                        0.2,
                        true,
                        "测试",
                        "审批摘要模板生成集成测试",
                        false);
        ModelProfileResponse created = ctx.modelProfileService().create(admin, request);
        ctx.jdbc()
                .update(
                        "UPDATE llm_model_profile_versions SET base_url = ? WHERE id = ?",
                        baseUrl,
                        created.id());
        ctx.modelProfileService().setDefault(admin, created.id());
    }

    private static AuthContext seedAdmin(PgToolGovernanceContext ctx) {
        return ToolIntegrationTestSupport.seedUserWithSession(
                ctx.jdbc(),
                "u_gen_admin",
                "ses_gen_admin",
                UserRole.SUPER_ADMIN,
                "G001",
                ctx.clock().instant());
    }

    private static AuthContext seedMember(PgToolGovernanceContext ctx) {
        return ToolIntegrationTestSupport.seedUserWithSession(
                ctx.jdbc(),
                "u_gen_member",
                "ses_gen_member",
                UserRole.MEMBER,
                "G002",
                ctx.clock().instant());
    }

    private static void generate(
            MockMvc mvc, String toolId, AuthContext actor, int expectedStatus, String expectedDetail)
            throws Exception {
        mvc.perform(post(String.format(ENDPOINT, toolId))
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor))
                .andExpect(status().is(expectedStatus))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.detail").value(expectedDetail));
    }

    private static List<String> messageContents(JsonNode request) {
        List<String> contents = new ArrayList<>();
        for (JsonNode message : request.get("messages")) {
            contents.add(message.get("content").asText());
        }
        return contents;
    }

    private static List<String> messageRoles(JsonNode request) {
        List<String> roles = new ArrayList<>();
        for (JsonNode message : request.get("messages")) {
            roles.add(message.get("role").asText());
        }
        return roles;
    }

    private static String parametersJsonFromPrompt(String prompt) {
        String startTag = "<parameters>\n";
        String endTag = "\n</parameters>";
        int start = prompt.indexOf(startTag);
        int end = prompt.lastIndexOf(endTag);
        assertThat(start).isGreaterThan(-1);
        assertThat(end).isGreaterThan(start);
        return prompt.substring(start + startTag.length(), end);
    }

    private static List<String> parameterNames(JsonNode parameters) {
        List<String> names = new ArrayList<>();
        for (JsonNode parameter : parameters) {
            names.add(parameter.get("name").asText());
        }
        return names;
    }

    @Test
    void generatesFromDescriptionAndSchemaWithoutPersisting() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent(VALID_TEMPLATE);
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_ok",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        McpToolEntity seeded =
                                seedTool(
                                        ctx,
                                        "tool_gen",
                                        "srv_gen",
                                        "向供应商付款并记录付款用途",
                                        paymentSchema());
                        seeded.setDisplayName("报销付款助手");
                        seeded.setApprovalSummaryTemplate("旧模板");
                        ctx.mcpToolMapper().updateById(seeded);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andExpect(jsonPath("$.template").value(VALID_TEMPLATE));

                        assertThat(llm.requestCount()).isEqualTo(1);
                        JsonNode request = llm.requestJson(0);
                        assertThat(request.get("model").asText()).isEqualTo("gpt-4o-mini");
                        assertThat(messageRoles(request)).containsExactly("system", "user");
                        String system = messageContents(request).get(0);
                        String user = messageContents(request).get(1);
                        assertThat(system).contains("审批摘要模板生成助手");
                        assertThat(user).contains("向供应商付款并记录付款用途");
                        assertThat(user).contains("\"name\":\"payee\"");
                        assertThat(user).contains("\"required\":true");
                        assertThat(user).contains("\"enum\"");
                        assertThat(user).doesNotContain("报销付款助手");
                        assertThat(user).doesNotContain("收款方");

                        McpToolEntity after = ctx.mcpToolMapper().selectById("tool_gen");
                        assertThat(after.getApprovalSummaryTemplate()).isEqualTo("旧模板");
                        assertThat(after.getDisplayName()).isEqualTo("报销付款助手");
                        assertThat(after.getDescription())
                                .isEqualTo("向供应商付款并记录付款用途");
                        assertThat(after.getInputSchema()).isEqualTo(paymentSchema());
                    });
        }
    }

    @Test
    void enforcesSuperAdminAndLeavesMissingOrSoftDeletedTargetsNotFound() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_auth",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        AuthContext member = seedMember(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        seedTool(ctx, "tool_gen", "srv_gen", "付款", paymentSchema());
                        seedServer(ctx, "srv_gone", admin.user().id());
                        seedTool(ctx, "tool_gone", "srv_gone", "付款", paymentSchema());
                        ctx.jdbc()
                                .update(
                                        "UPDATE mcp_servers SET deleted_at = now() WHERE id = ?",
                                        "srv_gone");

                        generate(ctx.mockMvc(), "tool_gen", member, 403, "mcp_admin_required");
                        ctx.mockMvc()
                                .perform(post(String.format(ENDPOINT, "tool_gen")))
                                .andExpect(status().isUnauthorized())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andExpect(jsonPath("$.detail").value("authentication_required"));
                        AuthContext stale =
                                new AuthContext(admin.user(), "ses_missing");
                        generate(ctx.mockMvc(), "tool_gen", stale, 401, "mcp_session_invalid");
                        generate(
                                ctx.mockMvc(),
                                "missing_tool",
                                admin,
                                404,
                                "mcp_tool_not_found");
                        generate(ctx.mockMvc(), "tool_gone", admin, 404, "mcp_tool_not_found");
                        assertThat(llm.requestCount()).isZero();
                    });
        }
    }

    @Test
    void returnsUnavailableWithoutCallingModelWhenDescriptionAndPropertiesAreEmpty()
            throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_empty",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        Map<String, Object> schema = new LinkedHashMap<>();
                        schema.put("type", "object");
                        schema.put("properties", Map.of());
                        seedTool(ctx, "tool_gen", "srv_gen", "   ", schema);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        generate(
                                ctx.mockMvc(),
                                "tool_gen",
                                admin,
                                422,
                                "mcp_tool_summary_template_unavailable");
                        assertThat(llm.requestCount()).isZero();
                    });
        }
    }

    @Test
    void stripsCodeFencesQuotesAndWhitespaceButKeepsFullWidthBrackets() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent(
                    "```text\n「[(${fmt(args['amount'])})] 元报销」\n```");
            llm.enqueueContent("【加急】[(${fmt(args['amount'])})] 元报销");
            llm.enqueueContent("\"[(${fmt(args['amount'])})] 元报销\"");
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_sanitize",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        seedTool(ctx, "tool_gen", "srv_gen", "付款", paymentSchema());
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(
                                        jsonPath("$.template")
                                                .value("[(${fmt(args['amount'])})] 元报销"));
                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(
                                        jsonPath("$.template")
                                                .value("【加急】[(${fmt(args['amount'])})] 元报销"));
                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(
                                        jsonPath("$.template")
                                                .value("[(${fmt(args['amount'])})] 元报销"));
                    });
        }
    }

    @Test
    void retriesOnceWithValidationErrorAndKeepsConversationContext() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent("[(${args['amount']})]");
            llm.enqueueContent("金额 [(${fmt(args['amount'])})] 元");
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_retry",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        seedTool(ctx, "tool_gen", "srv_gen", "付款", paymentSchema());
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(
                                        jsonPath("$.template")
                                                .value("金额 [(${fmt(args['amount'])})] 元"));
                        assertThat(llm.requestCount()).isEqualTo(2);
                        JsonNode first = llm.requestJson(0);
                        JsonNode second = llm.requestJson(1);
                        assertThat(messageRoles(second))
                                .containsExactly("system", "user", "assistant", "user");
                        assertThat(messageContents(second).subList(0, 2))
                                .isEqualTo(messageContents(first));
                        assertThat(messageContents(second).get(2))
                                .isEqualTo("[(${args['amount']})]");
                        assertThat(messageContents(second).get(3))
                                .contains("上次输出未通过校验")
                                .contains("输出表达式必须使用 fmt 或返回标量");
                    });
        }
    }

    @Test
    void returnsBadGatewayAfterRetryStillInvalidOrOverLength() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent("[(${args['amount']})]");
            llm.enqueueContent("[(${args['amount']})]");
            llm.enqueueContent("字".repeat(501));
            llm.enqueueContent("字".repeat(501));
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_retry_fail",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        McpToolEntity seeded =
                                seedTool(ctx, "tool_gen", "srv_gen", "付款", paymentSchema());
                        seeded.setApprovalSummaryTemplate("旧模板");
                        ctx.mcpToolMapper().updateById(seeded);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        generate(
                                ctx.mockMvc(),
                                "tool_gen",
                                admin,
                                502,
                                "mcp_tool_summary_template_generation_failed");
                        generate(
                                ctx.mockMvc(),
                                "tool_gen",
                                admin,
                                502,
                                "mcp_tool_summary_template_generation_failed");
                        assertThat(llm.requestCount()).isEqualTo(4);
                        assertThat(ctx.mcpToolMapper().selectById("tool_gen")
                                        .getApprovalSummaryTemplate())
                                .isEqualTo("旧模板");
                    });
        }
    }

    @Test
    void mapsMissingModelAndUpstreamFailureToBadGatewayWithoutLeakingDataIntoLogs()
            throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_failures",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        seedTool(
                                ctx,
                                "tool_gen",
                                "srv_gen",
                                "SENSITIVE-DESCRIPTION-ABC",
                                paymentSchemaWithSensitiveDescription());

                        Logger logger =
                                (Logger)
                                        LoggerFactory.getLogger(
                                                ApprovalSummaryTemplateGenerator.class);
                        ListAppender<ILoggingEvent> appender = new ListAppender<>();
                        appender.start();
                        logger.addAppender(appender);
                        try {
                            generate(
                                    ctx.mockMvc(),
                                    "tool_gen",
                                    admin,
                                    502,
                                    "mcp_tool_summary_template_generation_failed");
                            assertThat(llm.requestCount()).isZero();

                            seedDefaultModel(ctx, admin, llm.baseUrl(), 30);
                            llm.enqueueUpstreamError(
                                    500, "{\"error\":{\"message\":\"upstream failed\"}}");
                            generate(
                                    ctx.mockMvc(),
                                    "tool_gen",
                                    admin,
                                    502,
                                    "mcp_tool_summary_template_generation_failed");
                            assertThat(llm.requestCount()).isEqualTo(1);
                            assertThat(appender.list).isNotEmpty();
                            for (ILoggingEvent event : appender.list) {
                                String message = event.getFormattedMessage();
                                assertThat(message)
                                        .doesNotContain("SENSITIVE-DESCRIPTION-ABC")
                                        .doesNotContain("SENSITIVE-PARAM-ABC")
                                        .doesNotContain("sk-test-secret-key");
                            }
                        } finally {
                            logger.detachAppender(appender);
                        }
                    });
        }
    }

    private static Map<String, Object> paymentSchemaWithSensitiveDescription() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(
                "payee",
                new LinkedHashMap<>(
                        Map.of(
                                "type",
                                "string",
                                "description",
                                "SENSITIVE-PARAM-ABC")));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        return schema;
    }

    @Test
    void upstreamTimeoutReturnsBadGateway() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueDelayedContent(1500, VALID_TEMPLATE);
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_timeout",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        seedTool(ctx, "tool_gen", "srv_gen", "付款", paymentSchema());
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 1);
                        long startedAt = System.nanoTime();
                        generate(
                                ctx.mockMvc(),
                                "tool_gen",
                                admin,
                                502,
                                "mcp_tool_summary_template_generation_failed");
                        Duration elapsed =
                                Duration.ofNanos(System.nanoTime() - startedAt);
                        assertThat(elapsed).isLessThan(Duration.ofSeconds(10));
                    });
        }
    }

    @Test
    void prioritizesRequiredParametersWhenSchemaContextExceedsBudget() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent("金额 [(${fmt(args['amount'])})] 元");
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_budget",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        Map<String, Object> properties = new LinkedHashMap<>();
                        for (int index = 0; index < 60; index++) {
                            String name = "opt_" + index;
                            Map<String, Object> definition = new LinkedHashMap<>();
                            definition.put("type", "string");
                            definition.put("description", "o".repeat(200));
                            properties.put(name, definition);
                        }
                        properties.put(
                                "amount",
                                new LinkedHashMap<>(
                                        Map.of(
                                                "type",
                                                "number",
                                                "enum",
                                                List.of(1, 2, 3),
                                                "description",
                                                "金额")));
                        properties.put(
                                "items",
                                new LinkedHashMap<>(
                                        Map.of(
                                                "type",
                                                "array",
                                                "items",
                                                Map.of("type", "string"),
                                                "description",
                                                "明细列表")));
                        Map<String, Object> schema = new LinkedHashMap<>();
                        schema.put("type", "object");
                        schema.put("properties", properties);
                        schema.put("required", List.of("amount", "items"));
                        String description = "工具描述" + "D".repeat(3000) + "DESCTRUNCATED";
                        seedTool(ctx, "tool_gen", "srv_gen", description, schema);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk());
                        String user = messageContents(llm.requestJson(0)).get(1);
                        String parametersJson = parametersJsonFromPrompt(user);
                        assertThat(parametersJson.length())
                                .isLessThanOrEqualTo(
                                        ApprovalSummaryTemplateGenerator.MAX_SCHEMA_CONTEXT_CHARS);
                        JsonNode parameters = JSON.readTree(parametersJson);
                        List<String> names = parameterNames(parameters);
                        assertThat(names).contains("amount", "items");
                        assertThat(names).contains("opt_0");
                        assertThat(names).doesNotContain("opt_59");
                        assertThat(names.size()).isLessThan(62);
                        assertThat(names.size()).isGreaterThan(2);
                        JsonNode amount = null;
                        JsonNode items = null;
                        for (JsonNode parameter : parameters) {
                            if ("amount".equals(parameter.get("name").asText())) {
                                amount = parameter;
                            }
                            if ("items".equals(parameter.get("name").asText())) {
                                items = parameter;
                            }
                        }
                        assertThat(amount).isNotNull();
                        assertThat(amount.get("required").asBoolean()).isTrue();
                        assertThat(amount.get("type").asText()).isEqualTo("number");
                        List<Integer> enumValues = new ArrayList<>();
                        amount.get("enum").forEach(node -> enumValues.add(node.asInt()));
                        assertThat(enumValues).containsExactly(1, 2, 3);
                        assertThat(items).isNotNull();
                        assertThat(items.get("type").asText()).isEqualTo("array<string>");
                        assertThat(user).contains("工具描述");
                        assertThat(user).doesNotContain("DESCTRUNCATED");
                    });
        }
    }

    @Test
    void capsSchemaContextEvenWhenMinimalRequiredEntriesExceedBudget() throws Exception {
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent("摘要 [(${fmt(args['amount'])})]");
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_hard_budget",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        Map<String, Object> properties = new LinkedHashMap<>();
                        List<String> requiredNames = new ArrayList<>();
                        for (int index = 0; index < 300; index++) {
                            String name =
                                    String.format("required_%03d_", index) + "x".repeat(30);
                            requiredNames.add(name);
                            properties.put(
                                    name,
                                    new LinkedHashMap<>(
                                            Map.of("type", "string", "description", "必填参数")));
                        }
                        Map<String, Object> schema = new LinkedHashMap<>();
                        schema.put("type", "object");
                        schema.put("properties", properties);
                        schema.put("required", requiredNames);
                        seedTool(ctx, "tool_gen", "srv_gen", "批量必填参数工具", schema);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(ENDPOINT, "tool_gen"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk());
                        String user = messageContents(llm.requestJson(0)).get(1);
                        String parametersJson = parametersJsonFromPrompt(user);
                        assertThat(parametersJson.length())
                                .isLessThanOrEqualTo(
                                        ApprovalSummaryTemplateGenerator.MAX_SCHEMA_CONTEXT_CHARS);
                        JsonNode parameters = JSON.readTree(parametersJson);
                        List<String> names = parameterNames(parameters);
                        assertThat(names).isNotEmpty();
                        assertThat(names.size()).isLessThan(requiredNames.size());
                        assertThat(names).allMatch(name -> name.startsWith("required_"));
                        assertThat(parametersJson).doesNotContain("\"description\"");
                    });
        }
    }

    @Test
    void generatesAndValidatesResultSummaryTemplateAndRejectsMissingOutputSchema() throws Exception {
        String resultEndpoint = "/api/v1/admin/tools/%s/generate-result-summary-template";
        try (StubOpenAi llm = new StubOpenAi()) {
            llm.enqueueContent("已生成单号 [(${fmt(args['order_no'])})]");
            llm.enqueueContent("已生成单号 [(${fmt(result['order_no'])})]");
            ToolIntegrationTestSupport.withIsolatedPg(
                    "tool_gen_result",
                    ctx -> {
                        AuthContext admin = seedAdmin(ctx);
                        seedServer(ctx, "srv_gen", admin.user().id());
                        McpToolEntity noOutputTool =
                                seedTool(ctx, "tool_no_out", "srv_gen", "有描述无出参", paymentSchema());
                        noOutputTool.setOutputSchema(Map.of("type", "object"));
                        ctx.mcpToolMapper().updateById(noOutputTool);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(resultEndpoint, "tool_no_out"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isUnprocessableEntity())
                                .andExpect(
                                        jsonPath("$.detail")
                                                .value("mcp_tool_summary_template_unavailable"));
                        assertThat(llm.requestCount()).isEqualTo(0);

                        McpToolEntity withOutputTool =
                                seedTool(ctx, "tool_with_out", "srv_gen", "创建报销单", paymentSchema());
                        withOutputTool.setOutputSchema(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "order_no",
                                                Map.of("type", "string", "description", "报销单号"))));
                        ctx.mcpToolMapper().updateById(withOutputTool);
                        seedDefaultModel(ctx, admin, llm.baseUrl(), 30);

                        ctx.mockMvc()
                                .perform(
                                        post(String.format(resultEndpoint, "tool_with_out"))
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        admin))
                                .andExpect(status().isOk())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andExpect(
                                        jsonPath("$.template")
                                                .value("已生成单号 [(${fmt(result['order_no'])})]"));
                        assertThat(llm.requestCount()).isEqualTo(2);
                    });
        }
    }

}
