package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class McpTransportClientTest {

    @SuppressWarnings("unchecked")
    @Test
    void httpDiscoverParsesJsonAndSseResponsesAndEnforcesRedirectAndAuthGuards() throws Exception {
        HttpClient mockHttp = mock(HttpClient.class);
        HttpResponse<byte[]> initResp = mock(HttpResponse.class);
        HttpResponse<byte[]> notifyResp = mock(HttpResponse.class);
        HttpResponse<byte[]> listResp = mock(HttpResponse.class);

        when(initResp.statusCode()).thenReturn(200);
        when(initResp.headers())
                .thenReturn(
                        HttpHeaders.of(
                                Map.of(
                                        "Content-Type",
                                        List.of("text/event-stream"),
                                        "Mcp-Session-Id",
                                        List.of("mcp-sess-1")),
                                (k, v) -> true));
        when(initResp.body())
                .thenReturn(
                        ("event: message\n"
                                        + "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}}}}\n\n")
                                .getBytes(StandardCharsets.UTF_8));

        when(notifyResp.statusCode()).thenReturn(202);
        when(notifyResp.headers()).thenReturn(HttpHeaders.of(Map.of(), (k, v) -> true));
        when(notifyResp.body()).thenReturn(new byte[0]);

        when(listResp.statusCode()).thenReturn(200);
        when(listResp.headers())
                .thenReturn(
                        HttpHeaders.of(
                                Map.of("Content-Type", List.of("application/json")),
                                (k, v) -> true));
        when(listResp.body())
                .thenReturn(
                        """
                        {
                          "jsonrpc": "2.0",
                          "id": 2,
                          "result": {
                            "tools": [
                              {
                                "name": "query_crm",
                                "description": "查询客户\\u0007信息",
                                "inputSchema": {"type": "object", "properties": {"id": {"type": "string"}}}
                              }
                            ]
                          }
                        }
                        """
                                .getBytes(StandardCharsets.UTF_8));

        when(mockHttp.send(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(initResp, notifyResp, listResp);

        McpTransportClient client =
                new McpTransportClient(
                        Set.of("PATH"),
                        Map.of("PATH", "/usr/bin", "ATHENA_MCP_SECRET_KEY", "leak"),
                        mockHttp,
                        Duration.ofSeconds(10),
                        2 * 1024 * 1024);

        List<DiscoveredMcpTool> tools =
                client.discover(
                        new StreamableHttpConfig("https://mcp.corp.internal/rpc"),
                        Map.of("Authorization", "Bearer sec"));
        assertEquals(1, tools.size());
        assertEquals("query_crm", tools.get(0).remoteName());
        assertEquals("查询客户信息", tools.get(0).description());

        // 验证 3xx 重定向被拦截
        HttpResponse<byte[]> redirectResp = mock(HttpResponse.class);
        when(redirectResp.statusCode()).thenReturn(302);
        when(mockHttp.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(redirectResp);
        DomainException redirectEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                client.discover(
                                        new StreamableHttpConfig("https://mcp.corp.internal/rpc"),
                                        Map.of()));
        assertEquals("mcp_redirect_rejected", redirectEx.getCode());

        // 验证 401/403 被拦截
        HttpResponse<byte[]> deniedResp = mock(HttpResponse.class);
        when(deniedResp.statusCode()).thenReturn(403);
        when(mockHttp.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(deniedResp);
        DomainException deniedEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                client.discover(
                                        new StreamableHttpConfig("https://mcp.corp.internal/rpc"),
                                        Map.of()));
        assertEquals("mcp_access_denied", deniedEx.getCode());
    }

    @Test
    void stdioEnvironmentWhitelistBlocksAthenaSecretsAndPreservesServerCredentials() {
        McpTransportClient client =
                new McpTransportClient(
                        Set.of("PATH", "LANG", "ATHENA_MCP_SECRET_KEY"),
                        Map.of(
                                "PATH",
                                "/usr/bin:/bin",
                                "LANG",
                                "en_US.UTF-8",
                                "HOME",
                                "/Users/secret",
                                "ATHENA_MCP_SECRET_KEY",
                                "super-master-key",
                                "AWS_SECRET_ACCESS_KEY",
                                "aws-leak"),
                        HttpClient.newHttpClient(),
                        Duration.ofSeconds(5),
                        1024 * 1024);

        Map<String, String> env =
                client.buildStdioEnvironment(Map.of("MCP_API_TOKEN", "server-token-123"));
        assertEquals("/usr/bin:/bin", env.get("PATH"));
        assertEquals("en_US.UTF-8", env.get("LANG"));
        assertEquals("server-token-123", env.get("MCP_API_TOKEN"));
        assertFalse(env.containsKey("HOME"));
        assertFalse(env.containsKey("ATHENA_MCP_SECRET_KEY"));
        assertFalse(env.containsKey("AWS_SECRET_ACCESS_KEY"));
    }

    @Test
    void stdioDiscoverAndCallToolViaRealSubprocess() {
        // 使用 /bin/sh 模拟一个最小 JSON-RPC 2.0 MCP Server
        String script =
                "while IFS= read -r line; do "
                        + "case \"$line\" in "
                        + "*\\\"initialize\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}}}}' ;; "
                        + "*\\\"tools/list\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"echo_env\",\"description\":\"回显\",\"inputSchema\":{\"type\":\"object\"}}]}}' ;; "
                        + "*\\\"tools/call\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:'\"$MY_SECRET\"'\"}]}}' ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client =
                new McpTransportClient(
                        Set.of("PATH"),
                        Map.of("PATH", "/bin:/usr/bin", "ATHENA_SECRET", "forbidden"),
                        HttpClient.newHttpClient(),
                        Duration.ofSeconds(5),
                        1024 * 1024);

        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        List<DiscoveredMcpTool> tools =
                client.discover(config, Map.of("MY_SECRET", "val42"));
        assertEquals(1, tools.size());
        assertEquals("echo_env", tools.get(0).remoteName());

        JsonNode callResult =
                client.callTool(
                        config,
                        Map.of("MY_SECRET", "val42"),
                        "echo_env",
                        Map.of("msg", "hi"),
                        Duration.ofSeconds(5));
        assertTrue(callResult.get("content").isArray());
        assertEquals("ok:val42", callResult.get("content").get(0).get("text").asText());
    }

    @Test
    void rejectsCloudMetadataIpAndInvalidHttpUrl() {
        DomainException metadataEx =
                assertThrows(
                        DomainException.class,
                        () -> new StreamableHttpConfig("https://169.254.169.254/latest"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, metadataEx.getStatus());
        assertEquals("mcp_config_invalid", metadataEx.getCode());

        DomainException v4MappedEx =
                assertThrows(
                        DomainException.class,
                        () -> new StreamableHttpConfig("https://[::ffff:169.254.169.254]/rpc"));
        assertEquals("mcp_config_invalid", v4MappedEx.getCode());
    }
}
