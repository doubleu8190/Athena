package com.athena.config;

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
        OkHttpClient client = config.athenaOkHttpClient(new HttpClientProperties());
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
        HttpClientProperties httpProps = new HttpClientProperties();
        httpProps.setMaxRequests(256);
        httpProps.setMaxRequestsPerHost(96);
        httpProps.setMaxIdleConnections(32);
        httpProps.setKeepAliveDurationMinutes(3);
        httpProps.setConnectTimeoutSeconds(8);
        httpProps.setWriteTimeoutSeconds(12);
        httpProps.setReadTimeoutSeconds(24);
        httpProps.setRetryOnConnectionFailure(false);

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
        props.setRedis(new RedisProperties());
        props.getRedis().setUrl("redis://localhost:6379");
        props.setFeishu(new FeishuProperties());
        props.setMcp(new McpProperties());
        props.getMcp().setStdioBaseEnvNames("PATH");
        props.setSkill(new SkillProperties());
        props.getSkill().setPythonExecutable("/usr/bin/python3");
        props.getSkill().setTempRoot("/tmp");
        props.setSandbox(new SandboxProperties());
        props.setStorage(new StorageProperties());
        props.setEmbedding(new EmbeddingProperties());
        props.setRerank(new RerankProperties());
        props.setWorkers(new WorkersProperties());
        props.setGuardrails(new GuardrailsProperties());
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
