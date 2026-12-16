package com.athena.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.preference.PreferencePostgresTestSupport;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.HttpStatus;

class PreferenceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void validation_worksOffline() {
        PreferenceService service =
                new PreferenceService(null, null, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> service.updatePreferences("u1", "hi", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("memory_enabled_invalid")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThatThrownBy(() -> service.updatePreferences("u1", "bad\u0007ctrl", true))
                .isInstanceOf(DomainException.class)
                .hasMessage("custom_instructions_invalid");
    }

    @Test
    void getAndUpdatePreferences_insertsUpdatesAndValidatesInPostgres() throws Exception {
        PreferencePostgresTestSupport.withIsolatedSchema(
                "pref_crud",
                NOW,
                ctx -> {
                    PreferenceService service = ctx.preferenceService();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();

                    UserWorkProfileResponse missingDefault = service.getPreferences("u_missing");
                    assertThat(missingDefault.customInstructions()).isEmpty();
                    assertThat(missingDefault.memoryEnabled()).isTrue();
                    assertThat(missingDefault.updatedAt()).isNull();

                    assertThatThrownBy(() -> service.updatePreferences("u_missing", "hi", true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_not_found")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.UNAUTHORIZED);

                    PreferencePostgresTestSupport.seedMember(ctx, "u1", NOW);

                    UserWorkProfileResponse inserted =
                            service.updatePreferences("u1", "  Prefer concise Chinese.  ", true);
                    assertThat(inserted).isNotNull();
                    assertThat(inserted.customInstructions()).isEqualTo("Prefer concise Chinese.");
                    assertThat(inserted.memoryEnabled()).isTrue();
                    assertThat(inserted.updatedAt()).isEqualTo(NOW);

                    UserWorkProfileResponse loaded = service.getPreferences("u1");
                    assertThat(loaded.customInstructions()).isEqualTo("Prefer concise Chinese.");
                    assertThat(loaded.memoryEnabled()).isTrue();
                    assertThat(service.buildCustomInstructionsPromptContext("u1"))
                            .contains("Prefer concise Chinese.");

                    UserWorkProfileResponse updated =
                            service.updatePreferences("u1", "New", false);
                    assertThat(updated).isNotNull();
                    assertThat(updated.customInstructions()).isEqualTo("New");
                    assertThat(updated.memoryEnabled()).isFalse();
                    assertThat(service.getPreferences("u1").memoryEnabled()).isFalse();
                });
    }
}
