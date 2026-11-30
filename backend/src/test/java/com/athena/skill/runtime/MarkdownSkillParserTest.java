package com.athena.skill.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class MarkdownSkillParserTest {

    private final MarkdownSkillParser parser = new MarkdownSkillParser();

    @Test
    void parsesFrontmatterAndBodySuccessfully() {
        String content =
                """
                ---
                name: 周报助手
                description: 自动汇总研发周报
                slug: weekly-report
                ---
                # 操作指南
                请按项目汇总本周进展。
                """;
        SkillDraft draft =
                parser.parseUploadedMarkdown("weekly.md", content.getBytes(StandardCharsets.UTF_8));
        assertEquals("周报助手", draft.name());
        assertEquals("自动汇总研发周报", draft.description());
        assertEquals("weekly-report", draft.slug());
        assertEquals("# 操作指南\n请按项目汇总本周进展。\n", draft.guide());
    }

    @Test
    void rejectsUnsupportedFrontmatterFieldWithFieldLocationWithoutEchoingContent() {
        String content =
                """
                ---
                name: 测试技能
                secret_token: super-sensitive-yaml-value
                ---
                正文内容
                """;
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                parser.parseUploadedMarkdown(
                                        "test.md", content.getBytes(StandardCharsets.UTF_8)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("skill_frontmatter_field_unsupported", ex.getCode());
        assertEquals("secret_token", ex.getField());
    }

    @Test
    void rejectsNonMarkdownExtensionAndEmptyContent() {
        DomainException extEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                parser.parseUploadedMarkdown(
                                        "skill.txt", "hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals("skill_markdown_filename_invalid", extEx.getCode());
        assertEquals("file", extEx.getField());

        DomainException emptyEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.parseUploadedMarkdown("empty.md", new byte[0]));
        assertEquals("skill_markdown_empty", emptyEx.getCode());
    }

    @Test
    void validatesContentBoundsAndControlCharacters() {
        DomainException nameEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.validateContent("  ", "desc", "guide"));
        assertEquals("skill_name_invalid", nameEx.getCode());
        assertEquals("name", nameEx.getField());

        DomainException ctrlEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.validateContent("名称", "描述\u0007", "guide"));
        assertEquals("skill_description_invalid", ctrlEx.getCode());
        assertEquals("description", ctrlEx.getField());
    }
}
