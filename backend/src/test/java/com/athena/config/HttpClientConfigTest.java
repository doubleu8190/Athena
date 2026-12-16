package com.athena.config;

import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SecurityProperties;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.HttpClientProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.WorkersProperties;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class HttpClientConfigTest {

    @Test
    void isTimeoutException_detectsSocketAndInterruptedTimeoutAcrossCauseChain() {
        assertThat(HttpClientConfig.isTimeoutException(null)).isFalse();
        assertThat(HttpClientConfig.isTimeoutException(new IllegalStateException("other"))).isFalse();
        assertThat(HttpClientConfig.isTimeoutException(new SocketTimeoutException("read timed out"))).isTrue();
        assertThat(HttpClientConfig.isTimeoutException(new RuntimeException(new InterruptedIOException("call Timeout")))).isTrue();
        assertThat(HttpClientConfig.isTimeoutException(new InterruptedIOException("cancelled"))).isFalse();
    }

    @Test
    void athenaOkHttpClient_buildsConfiguredClientAndDestroysCleanly() {
        HttpClientConfig config = new HttpClientConfig();
        OkHttpClient client = config.athenaOkHttpClient(HttpClientProperties.defaults());
        assertThat(client.followRedirects()).isFalse();
        assertThat(client.followSslRedirects()).isFalse();
        assertThat(client.dispatcher().getMaxRequests()).isEqualTo(128);
        assertThat(client.dispatcher().getMaxRequestsPerHost()).isEqualTo(64);
        assertThat(client.connectTimeoutMillis()).isEqualTo(15_000);
        assertThat(client.writeTimeoutMillis()).isEqualTo(30_000);
        assertThat(client.readTimeoutMillis()).isEqualTo(60_000);
        assertThat(client.retryOnConnectionFailure()).isTrue();
        config.destroy();
    }

    @Test
    void athenaOkHttpClient_appliesCustomHttpClientPropertiesWhileKeepingRedirectBaseline() {
        HttpClientProperties httpProps =
                TestProperties.httpClient()
                        .maxRequests(256)
                        .maxRequestsPerHost(96)
                        .maxIdleConnections(32)
                        .keepAliveDurationMinutes(3)
                        .connectTimeoutSeconds(8)
                        .writeTimeoutSeconds(12)
                        .readTimeoutSeconds(24)
                        .retryOnConnectionFailure(false)
                        .build();

        HttpClientConfig config = new HttpClientConfig();
        OkHttpClient client = config.athenaOkHttpClient(httpProps);
        assertThat(client.dispatcher().getMaxRequests()).isEqualTo(256);
        assertThat(client.dispatcher().getMaxRequestsPerHost()).isEqualTo(96);
        assertThat(client.connectTimeoutMillis()).isEqualTo(8_000);
        assertThat(client.writeTimeoutMillis()).isEqualTo(12_000);
        assertThat(client.readTimeoutMillis()).isEqualTo(24_000);
        assertThat(client.retryOnConnectionFailure()).isFalse();
        assertThat(client.followRedirects()).isFalse();
        assertThat(client.followSslRedirects()).isFalse();
        config.destroy();
    }

    @Test
    void athenaProperties_gettersSettersAndCancelPollInterval() {
        AthenaProperties props = new AthenaProperties();
        props.setCookieSecure(true);
        props.setPublicOrigin("https://athena.example");
        RedisProperties redis = TestProperties.redis().url("redis://localhost:6379").build();
        McpProperties mcp = TestProperties.mcp().stdioBaseEnvNames("PATH").build();
        SkillProperties skill = TestProperties.skill()
                .pythonExecutable("/usr/bin/python3")
                .tempRoot("/tmp")
                .build();
        SecurityProperties security = new SecurityProperties(null, null);

        assertThat(props.isCookieSecure()).isTrue();
        assertThat(props.getPublicOrigin()).isEqualTo("https://athena.example");
        assertThat(redis.url()).isEqualTo("redis://localhost:6379");
        assertThat(mcp.stdioBaseEnvNames()).isEqualTo("PATH");
        assertThat(skill.pythonExecutable()).isEqualTo("/usr/bin/python3");
        assertThat(skill.tempRoot()).isEqualTo("/tmp");
        assertThat(security.identityBoundParams()).containsKey("operator_no");

        RunWorkerProperties fastPoll = TestProperties.runWorker().cancelPollSeconds(0.01).build();
        assertThat(fastPoll.resolveCancelPollInterval().toMillis()).isEqualTo(50L);
        RunWorkerProperties invalidPoll = TestProperties.runWorker().cancelPollSeconds(-1.0).build();
        assertThat(invalidPoll.resolveCancelPollInterval().toMillis()).isEqualTo(1000L);
    }
}
