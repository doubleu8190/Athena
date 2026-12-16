package com.athena.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.common.enums.SandboxMode;
import com.athena.config.properties.FeishuProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.SandboxProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AthenaGuardrailValidatorTest {

    private static AthenaProperties validProductionProps() {
        AthenaProperties props = new AthenaProperties();
        props.setEnv("production");
        props.setAuthMockEnabled(false);
        return props;
    }

    private static RedisProperties validRedisProps() {
        return TestProperties.redis().url("redis://redis:6379/0").build();
    }

    private static SandboxProperties validSandboxProps() {
        return TestProperties.sandbox()
                .mode(SandboxMode.REMOTE)
                .endpoint("http://sandbox-gateway:8090")
                .authToken("sandbox-secret")
                .build();
    }

    @Test
    void productionRequiresRemoteSandboxModeAndCredentials() {
        SandboxProperties localSandbox = TestProperties.sandbox(validSandboxProps())
                .mode(SandboxMode.LOCAL)
                .build();
        IllegalStateException modeErr =
                assertThrows(
                        IllegalStateException.class,
                        () -> new AthenaGuardrailValidator(
                                validProductionProps(),
                                GuardrailsProperties.defaults(),
                                validRedisProps(),
                                FeishuProperties.defaults(),
                                localSandbox,
                                new MockEnvironment())
                                .validate());
        assertEquals("sandbox_remote_required_in_production", modeErr.getMessage());

        SandboxProperties missingToken = TestProperties.sandbox(validSandboxProps())
                .authToken(" ")
                .build();
        IllegalStateException cfgErr =
                assertThrows(
                        IllegalStateException.class,
                        () -> new AthenaGuardrailValidator(
                                validProductionProps(),
                                GuardrailsProperties.defaults(),
                                validRedisProps(),
                                FeishuProperties.defaults(),
                                missingToken,
                                new MockEnvironment())
                                .validate());
        assertEquals("sandbox_config_incomplete_in_production", cfgErr.getMessage());

        assertDoesNotThrow(
                () -> new AthenaGuardrailValidator(
                        validProductionProps(),
                        GuardrailsProperties.defaults(),
                        validRedisProps(),
                        FeishuProperties.defaults(),
                        validSandboxProps(),
                        new MockEnvironment())
                        .validate());
    }
}
