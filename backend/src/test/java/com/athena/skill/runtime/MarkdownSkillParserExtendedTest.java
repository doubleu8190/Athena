package com.athena.skill.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MarkdownSkillParserExtendedTest {

    private final MarkdownSkillParser parser = new MarkdownSkillParser();

    @Test
    void validateContent_starterPrompt_slug_andUploadedMarkdownErrors() {
        SkillDraft valid = parser.validateContent("  My Skill ", " Helpful desc ", "# Guide\nStep 1");
        assertThat(valid.name()).isEqualTo("My Skill");
        assertThat(valid.description()).isEqualTo("Helpful desc");

        assertThatThrownBy(() -> parser.validateContent("  ", "D", "G")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateContent("N\u0000", "D", "G")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateContent("N", "  ", "G")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateContent("N", "D", "  ")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateContent("N", "D", "G\u0000")).isInstanceOf(DomainException.class);

        assertThat(parser.validateStarterPrompt(null)).isNull();
        assertThat(parser.validateStarterPrompt("   ")).isNull();
        assertThat(parser.validateStarterPrompt("  Run weekly check  ")).isEqualTo("Run weekly check");
        assertThatThrownBy(() -> parser.validateStarterPrompt("bad\u0000prompt")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateStarterPrompt("a".repeat(2001))).isInstanceOf(DomainException.class);

        assertThat(parser.validateOptionalAdminSlug(null)).isNull();
        assertThat(parser.validateOptionalAdminSlug("  ")).isNull();
        assertThat(parser.validateOptionalAdminSlug("my-skill-1")).isEqualTo("my-skill-1");
        assertThatThrownBy(() -> parser.validateOptionalAdminSlug("INVALID_SLUG")).isInstanceOf(DomainException.class);

        assertThat(parser.resolveVersionLabel(null, 3)).isEqualTo("v3");
        assertThat(parser.resolveVersionLabel("  ", 2)).isEqualTo("v2");
        assertThat(parser.resolveVersionLabel("1.2.0", 2)).isEqualTo("1.2.0");

        // Invalid uploaded markdown cases
        assertThatThrownBy(() -> parser.parseUploadedMarkdown("bad.txt", "hi".getBytes()))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.parseUploadedMarkdown("empty.md", new byte[0]))
                .isInstanceOf(DomainException.class);
        SkillDraft noFm = parser.parseUploadedMarkdown("nofm.md", "# Just heading\nSome body".getBytes(StandardCharsets.UTF_8));
        assertThat(noFm.guide()).contains("Just heading");
        assertThatThrownBy(() -> parser.parseUploadedMarkdown("badfm.md", "---\n- list\n---\nbody".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.parseUploadedMarkdown("badutf8.md", new byte[] {(byte) 0xFF, (byte) 0xFE}))
                .isInstanceOf(DomainException.class);
    }
}
