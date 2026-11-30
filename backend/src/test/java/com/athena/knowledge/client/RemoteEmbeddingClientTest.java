package com.athena.knowledge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties.EmbeddingProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * RemoteEmbeddingClient 单元测试：验证分批调用、send_dimensions 开关与向量维度校验。
 */
class RemoteEmbeddingClientTest {

    @SuppressWarnings("unchecked")
    @Test
    void embedBatchesRequestsAndReordersByIndex() throws Exception {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl("https://embed.example.com/v1");
        props.setApiKey("sk-test");
        props.setModel("BAAI/bge-m3");
        props.setDimensions(3);
        props.setBatchSize(2);
        props.setSendDimensions(true);

        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> resp1 = mock(HttpResponse.class);
        when(resp1.statusCode()).thenReturn(200);
        when(resp1.body())
                .thenReturn(
                        """
                        {"data":[
                          {"index":1,"embedding":[0.2,0.3,0.4]},
                          {"index":0,"embedding":[0.1,0.2,0.3]}
                        ]}
                        """);
        HttpResponse<String> resp2 = mock(HttpResponse.class);
        when(resp2.statusCode()).thenReturn(200);
        when(resp2.body())
                .thenReturn(
                        """
                        {"data":[
                          {"index":0,"embedding":[0.5,0.6,0.7]}
                        ]}
                        """);

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(resp1, resp2);

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, httpClient);
        List<float[]> vectors = client.embed(List.of("first", "second", "third"));

        assertEquals(3, vectors.size());
        assertEquals(0.1f, vectors.get(0)[0], 1e-6f);
        assertEquals(0.2f, vectors.get(1)[0], 1e-6f);
        assertEquals(0.5f, vectors.get(2)[0], 1e-6f);
        assertEquals("openai_compatible:BAAI/bge-m3:3", client.profileId());

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, times(2)).send(captor.capture(), any());
        assertTrue(captor.getValue().headers().firstValue("Authorization").isPresent());
    }

    @SuppressWarnings("unchecked")
    @Test
    void dimensionMismatchThrowsEmbeddingException() throws Exception {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl("https://embed.example.com/v1");
        props.setDimensions(4);
        props.setSendDimensions(false);

        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(200);
        when(resp.body()).thenReturn("""
                {"data":[{"index":0,"embedding":[0.1,0.2]}]}
                """);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(resp);

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, httpClient);
        EmbeddingException ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("hello")));
        assertEquals("embedding_dimensions_mismatch", ex.getCode());
        assertFalse(ex.isRetryable());
    }
}
