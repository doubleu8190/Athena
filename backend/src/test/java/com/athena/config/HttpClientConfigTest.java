package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;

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
        OkHttpClient client = config.athenaOkHttpClient(new AthenaProperties());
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
        AthenaProperties props = new AthenaProperties();
        AthenaProperties.HttpClientProperties httpProps = new AthenaProperties.HttpClientProperties();
        httpProps.setMaxRequests(256);
        httpProps.setMaxRequestsPerHost(96);
        httpProps.setMaxIdleConnections(32);
        httpProps.setKeepAliveDurationMinutes(3);
        httpProps.setConnectTimeoutSeconds(8);
        httpProps.setWriteTimeoutSeconds(12);
        httpProps.setReadTimeoutSeconds(24);
        httpProps.setRetryOnConnectionFailure(false);
        props.setHttpClient(httpProps);

        HttpClientConfig config = new HttpClientConfig();
        OkHttpClient client = config.athenaOkHttpClient(props);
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
        props.setRedis(new AthenaProperties.RedisProperties());
        props.getRedis().setUrl("redis://localhost:6379");
        props.setFeishu(new AthenaProperties.FeishuProperties());
        props.setMcp(new AthenaProperties.McpProperties());
        props.getMcp().setStdioBaseEnvNames("PATH");
        props.setSkill(new AthenaProperties.SkillProperties());
        props.getSkill().setPythonExecutable("/usr/bin/python3");
        props.getSkill().setTempRoot("/tmp");
        props.setSandbox(new AthenaProperties.SandboxProperties());
        props.setStorage(new AthenaProperties.StorageProperties());
        props.setEmbedding(new AthenaProperties.EmbeddingProperties());
        props.setRerank(new AthenaProperties.RerankProperties());
        props.setWorkers(new AthenaProperties.WorkersProperties());
        props.setGuardrails(new AthenaProperties.GuardrailsProperties());
        props.setSecurity(null);

        assertThat(props.isCookieSecure()).isTrue();
        assertThat(props.getPublicOrigin()).isEqualTo("https://athena.example");
        assertThat(props.getRedis().getUrl()).isEqualTo("redis://localhost:6379");
        assertThat(props.getMcp().getStdioBaseEnvNames()).isEqualTo("PATH");
        assertThat(props.getSkill().getPythonExecutable()).isEqualTo("/usr/bin/python3");
        assertThat(props.getSkill().getTempRoot()).isEqualTo("/tmp");
        assertThat(props.getSecurity().getIdentityBoundParams()).containsKey("operator_no");

        props.getWorkers().getRun().setCancelPollSeconds(0.01);
        assertThat(props.getWorkers().getRun().resolveCancelPollInterval().toMillis()).isEqualTo(50L);
        props.getWorkers().getRun().setCancelPollSeconds(-1.0);
        assertThat(props.getWorkers().getRun().resolveCancelPollInterval().toMillis()).isEqualTo(1000L);
    }
}
