package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.HttpClientProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.MaintenanceWorkerProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.RetryProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.sandbox.DelegatingSandboxExecutionClient;
import com.athena.storage.ObjectStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class AthenaPropertiesConfigTest {

    @Configuration
    @EnableConfigurationProperties(AthenaProperties.class)
    @ConfigurationPropertiesScan("com.athena.config.properties")
    static class PropertiesRootConfig {}

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            PropertiesRootConfig.class,
                            HttpClientConfig.class,
                            com.athena.pubsub.RedisStreamConfig.class,
                            ObjectStorageService.class,
                            DelegatingSandboxExecutionClient.class);

    @Test
    void exposesAllPropertySlicesAsInjectableBeansAndWiresBusinessComponents() {
        contextRunner
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withPropertyValues(
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=6379",
                        "athena.storage.bucket=athena-slice-bucket",
                        "athena.sandbox.mode=remote",
                        "athena.sandbox.endpoint=http://sandbox:8090",
                        "athena.sandbox.auth-token=slice-token",
                        "athena.http-client.max-requests=200")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context.getBean(AthenaProperties.class)).isNotNull();
                            assertThat(context.getBean(RedisProperties.class)).isNotNull();
                            assertThat(context.getBean(LlmProperties.class)).isNotNull();
                            assertThat(context.getBean(McpProperties.class)).isNotNull();
                            assertThat(context.getBean(SkillProperties.class)).isNotNull();
                            assertThat(context.getBean(SandboxProperties.class).endpoint())
                                    .isEqualTo("http://sandbox:8090");
                            assertThat(context.getBean(StorageProperties.class).bucket())
                                    .isEqualTo("athena-slice-bucket");
                            assertThat(context.getBean(EmbeddingProperties.class)).isNotNull();
                            assertThat(context.getBean(QdrantProperties.class)).isNotNull();
                            assertThat(context.getBean(RerankProperties.class)).isNotNull();
                            assertThat(context.getBean(OcrProperties.class)).isNotNull();
                            assertThat(context.getBean(RunWorkerProperties.class)).isNotNull();
                            assertThat(context.getBean(KnowledgeWorkerProperties.class)).isNotNull();
                            assertThat(context.getBean(MaintenanceWorkerProperties.class)).isNotNull();
                            assertThat(context.getBean(GuardrailsProperties.class)).isNotNull();
                            assertThat(context.getBean(HttpClientProperties.class).maxRequests())
                                    .isEqualTo(200);
                            assertThat(context.getBean(SecurityProperties.class)).isNotNull();
                            RunStreamProperties runStream = context.getBean(RunStreamProperties.class);
                            assertThat(runStream.readBlockMs()).isEqualTo(1_000L);
                            assertThat(runStream.readCount()).isEqualTo(100);
                            assertThat(runStream.heartbeatIntervalMs()).isEqualTo(15_000L);
                            assertThat(runStream.maxConnectionDurationMs()).isEqualTo(0L);
                            assertThat(context.getBean(EvalProperties.class)).isNotNull();
                            assertThat(context.getBean(ToolProperties.class)).isNotNull();
                            assertThat(context.getBean(RetryProperties.class)).isNotNull();

                            assertThat(context.getBean(ObjectStorageService.class)).isNotNull();
                            DelegatingSandboxExecutionClient sandboxClient =
                                    context.getBean(DelegatingSandboxExecutionClient.class);
                            assertThat(sandboxClient.isRemote()).isTrue();
                            assertThat(sandboxClient.isIsolatedRuntimeAvailable()).isTrue();
                        });
    }

    @Test
    void validatesSessionCookieNameAtConfigurationBindingTime() {
        ApplicationContextRunner propertiesOnlyRunner =
                new ApplicationContextRunner().withUserConfiguration(PropertiesRootConfig.class);

        propertiesOnlyRunner
                .withPropertyValues("athena.session-cookie-name=  custom_athena_sid  ")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context.getBean(AthenaProperties.class).getSessionCookieName())
                                    .isEqualTo("custom_athena_sid");
                        });

        propertiesOnlyRunner
                .withPropertyValues("athena.session-cookie-name=   ")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context.getBean(AthenaProperties.class).getSessionCookieName())
                                    .isEqualTo("athena_session");
                        });

        for (String invalidName : new String[] {"bad name", "bad;name", "bad=name", "sid,1"}) {
            propertiesOnlyRunner
                    .withPropertyValues("athena.session-cookie-name=" + invalidName)
                    .run(
                            context -> {
                                assertThat(context).hasFailed();
                                assertThat(context.getStartupFailure())
                                        .hasRootCauseInstanceOf(IllegalArgumentException.class);
                            });
        }
    }

    @Test
    void validatesSessionTtlBoundsAtConfigurationBindingTime() {
        ApplicationContextRunner propertiesOnlyRunner =
                new ApplicationContextRunner().withUserConfiguration(PropertiesRootConfig.class);

        propertiesOnlyRunner
                .withPropertyValues(
                        "athena.session-ttl-seconds=" + Integer.MAX_VALUE,
                        "athena.remember-session-ttl-seconds=86400")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            AthenaProperties props = context.getBean(AthenaProperties.class);
                            assertThat(props.getSessionTtlSeconds()).isEqualTo(Integer.MAX_VALUE);
                            assertThat(props.getRememberSessionTtlSeconds()).isEqualTo(86400L);
                        });

        long overflowValue = (long) Integer.MAX_VALUE + 1L;
        for (String prop :
                new String[] {
                    "athena.session-ttl-seconds=0",
                    "athena.session-ttl-seconds=-10",
                    "athena.session-ttl-seconds=" + overflowValue,
                    "athena.remember-session-ttl-seconds=0",
                    "athena.remember-session-ttl-seconds=" + overflowValue
                }) {
            propertiesOnlyRunner
                    .withPropertyValues(prop)
                    .run(
                            context -> {
                                assertThat(context).hasFailed();
                                assertThat(context.getStartupFailure())
                                        .hasRootCauseInstanceOf(IllegalArgumentException.class);
                            });
        }
    }

    @Test
    void validatesSandboxTimeoutBoundsAtConfigurationBindingTime() {
        ApplicationContextRunner propertiesOnlyRunner =
                new ApplicationContextRunner().withUserConfiguration(PropertiesRootConfig.class);

        propertiesOnlyRunner
                .withPropertyValues(
                        "athena.sandbox.timeout-seconds=45",
                        "athena.sandbox.max-timeout-seconds=120")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            SandboxProperties sandbox = context.getBean(SandboxProperties.class);
                            assertThat(sandbox.timeoutSeconds()).isEqualTo(45);
                            assertThat(sandbox.maxTimeoutSeconds()).isEqualTo(120);
                        });

        for (String prop :
                new String[] {
                    "athena.sandbox.timeout-seconds=0",
                    "athena.sandbox.timeout-seconds=-5",
                    "athena.sandbox.max-timeout-seconds=0",
                    "athena.sandbox.max-timeout-seconds=-10"
                }) {
            propertiesOnlyRunner
                    .withPropertyValues(prop)
                    .run(
                            context -> {
                                assertThat(context).hasFailed();
                                assertThat(context.getStartupFailure())
                                        .hasRootCauseInstanceOf(IllegalArgumentException.class);
                            });
        }
    }

    @Test
    void bindsRunStreamHeartbeatAndOptionalMaxDurationProperties() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesRootConfig.class)
                .withPropertyValues(
                        "athena.run-stream.read-block-ms=500",
                        "athena.run-stream.read-count=50",
                        "athena.run-stream.heartbeat-interval-ms=5000",
                        "athena.run-stream.max-connection-duration-ms=60000")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            RunStreamProperties props = context.getBean(RunStreamProperties.class);
                            assertThat(props.readBlockMs()).isEqualTo(500L);
                            assertThat(props.readCount()).isEqualTo(50);
                            assertThat(props.heartbeatIntervalMs()).isEqualTo(5_000L);
                            assertThat(props.maxConnectionDurationMs()).isEqualTo(60_000L);
                        });
    }
}
