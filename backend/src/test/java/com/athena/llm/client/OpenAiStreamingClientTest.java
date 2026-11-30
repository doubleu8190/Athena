package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientTest {

    private HttpClient mockHttpClient;
    private OpenAiStreamingClient client;

    @BeforeEach
    void setUp() {
        mockHttpClient = mock(HttpClient.class);
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        client = new OpenAiStreamingClient(mockHttpClient, mapper);
    }

    private RuntimeModelProfile runtimeProfile() {
        return new RuntimeModelProfile(
                "llmprof_1",
                "TestModel",
                "https://api.openai.com/v1",
                "gpt-4o",
                "sk-test-secret",
                128_000,
                "o200k_base",
                true,
                true,
                false,
                4096,
                30,
                120,
                4,
                0.2,
                false,
                1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamsContentReasoningToolCallsAndUsage() throws Exception {
        String sseBody =
                """
                data: {"choices":[{"delta":{"reasoning_content":"思考中..."}}]}

                data: {"choices":[{"delta":{"content":"你好，"}}]}

                data: {"choices":[{"delta":{"content":"Athena！"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"search_","arguments":"{\\"q\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"docs","arguments":"\\"Java\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}

                data: [DONE]
                """;

        HttpResponse<InputStream> mockResp = mock(HttpResponse.class);
        when(mockResp.statusCode()).thenReturn(200);
        when(mockResp.body())
                .thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        when(mockHttpClient.send(
                        any(HttpRequest.class),
                        any(HttpResponse.BodyHandler.class)))
                .thenReturn(mockResp);

        StringBuilder streamedText = new StringBuilder();
        StringBuilder streamedReasoning = new StringBuilder();
        StreamResult result =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "hi")),
                                null,
                                null,
                                512,
                                null,
                                10),
                        new StreamListener() {
                            @Override
                            public void onContentDelta(String delta) {
                                streamedText.append(delta);
                            }

                            @Override
                            public void onReasoningDelta(String delta) {
                                streamedReasoning.append(delta);
                            }
                        });

        assertEquals("你好，Athena！", streamedText.toString());
        assertEquals("思考中...", streamedReasoning.toString());
        assertEquals("你好，Athena！", result.content());
        assertEquals("tool_calls", result.finishReason());
        assertEquals(1, result.toolCalls().size());
        assertEquals("call_1", result.toolCalls().get(0).id());
        assertEquals("search_docs", result.toolCalls().get(0).name());
        assertEquals("{\"q\":\"Java\"}", result.toolCalls().get(0).arguments());
        assertNotNull(result.usage());
        assertTrue(result.usage().isComplete());
        assertEquals(12, result.usage().inputTokens());
        assertEquals(8, result.usage().outputTokens());
        assertEquals(20, result.usage().totalTokens());
    }

    @Test
    @SuppressWarnings("unchecked")
    void completesNonStreamingRequest() throws Exception {
        String jsonBody =
                """
                {
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {"role": "assistant", "content": "精简标题"}
                    }
                  ],
                  "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}
                }
                """;

        HttpResponse<String> mockResp = mock(HttpResponse.class);
        when(mockResp.statusCode()).thenReturn(200);
        when(mockResp.body()).thenReturn(jsonBody);
        when(mockHttpClient.send(
                        any(HttpRequest.class),
                        any(HttpResponse.BodyHandler.class)))
                .thenReturn(mockResp);

        CompleteResult res =
                client.complete(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "总结")),
                                null,
                                null,
                                128,
                                0.0,
                                10));

        assertEquals("精简标题", res.content());
        assertEquals("stop", res.finishReason());
        assertEquals(14, res.usage().totalTokens());
    }

    @Test
    @SuppressWarnings("unchecked")
    void buffersMultilineDataEventBeforeParsingJson() throws Exception {
        String sseBody =
                """
                data: {"choices":[{"delta":
                data: {"content":"多行分片"}}]}

                data: [DONE]
                """;

        HttpResponse<InputStream> mockResp = mock(HttpResponse.class);
        when(mockResp.statusCode()).thenReturn(200);
        when(mockResp.body())
                .thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        when(mockHttpClient.send(
                        any(HttpRequest.class),
                        any(HttpResponse.BodyHandler.class)))
                .thenReturn(mockResp);

        StreamResult result =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "hi")),
                                null,
                                null,
                                512,
                                null,
                                10),
                        null);

        assertEquals("多行分片", result.content());
    }
}
