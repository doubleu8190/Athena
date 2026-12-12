package com.athena.config;

import com.athena.sandbox.enums.SandboxMode;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AthenaGuardrailValidatorTest {

    private static AthenaProperties validProductionProps() {
        AthenaProperties props = new AthenaProperties();
        props.setEnv("production");
        props.setAuthMockEnabled(false);
        props.getRedis().setUrl("redis://redis:6379/0");
        props.getSandbox().setMode(SandboxMode.REMOTE);
        props.getSandbox().setEndpoint("http://sandbox-gateway:8090");
        props.getSandbox().setAuthToken("sandbox-secret");
        return props;
    }

    @Test
    void productionRequiresRemoteSandboxModeAndCredentials() {
        AthenaProperties localSandbox = validProductionProps();
        localSandbox.getSandbox().setMode(SandboxMode.LOCAL);
        IllegalStateException modeErr =
                assertThrows(
                        IllegalStateException.class,
                        () -> new AthenaGuardrailValidator(localSandbox, new MockEnvironment()).validate());
        assertEquals("sandbox_remote_required_in_production", modeErr.getMessage());

        AthenaProperties missingToken = validProductionProps();
        missingToken.getSandbox().setAuthToken(" ");
        IllegalStateException cfgErr =
                assertThrows(
                        IllegalStateException.class,
                        () -> new AthenaGuardrailValidator(missingToken, new MockEnvironment()).validate());
        assertEquals("sandbox_config_incomplete_in_production", cfgErr.getMessage());

        assertDoesNotThrow(
                () ->
                        new AthenaGuardrailValidator(validProductionProps(), new MockEnvironment())
                                .validate());
    }
}
