package com.athena.skill.runtime;

import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.web.DomainException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import com.athena.skill.model.SkillModels;

/**
 * 纯 Markdown Skill 的 YAML frontmatter 与正文协议解析器（使用 SnakeYAML SafeConstructor）。
 */
@Component
public class MarkdownSkillParser {

    private static final Set<String> ALLOWED_METADATA_FIELDS = Set.of("name", "description", "slug");
    private static final Pattern FRONTMATTER_PATTERN =
            Pattern.compile(
                    "\\A---[ \\t]*\\r?\\n(?<metadata>.*?)(?:\\r?\\n)---[ \\t]*(?:\\r?\\n|\\Z)",
                    Pattern.DOTALL);
    private static final Pattern SKILL_SLUG_PATTERN =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$");

    /**
     * 解析上传的 Markdown 文件（允许 frontmatter 缺省 name/description）。
     */
    public SkillDraft parseUploadedMarkdown(String filename, byte[] rawBytes) {
        if (filename == null || !filename.replace('\\', '/').toLowerCase(Locale.ROOT).endsWith(".md")) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_markdown_filename_invalid",
                    "file",
                    null);
        }
        if (rawBytes == null || rawBytes.length == 0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_markdown_empty", "file", null);
        }
        if (rawBytes.length > SkillModels.MAX_PERSONAL_MARKDOWN_BYTES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_markdown_too_large", "file", null);
        }
        String text = decodeUtf8WithOptionalBom(rawBytes);
        validateMarkdownText(text);

        String name = "";
        String description = "";
        String slug = null;
        String guide = text;

        if (text.startsWith("---")) {
            Matcher matcher = FRONTMATTER_PATTERN.matcher(text);
            if (matcher.find()) {
                Map<String, Object> metadata = loadYamlMapping(matcher.group("metadata"));
                if (metadata != null) {
                    name = extractOptionalText(metadata, "name", SkillModels.MAX_SKILL_NAME_CHARACTERS);
                    description =
                            extractOptionalText(
                                    metadata,
                                    "description",
                                    SkillModels.MAX_SKILL_DESCRIPTION_CHARACTERS);
                    Object rawSlug = metadata.get("slug");
                    if (rawSlug != null) {
                        if (!(rawSlug instanceof String s) || !SKILL_SLUG_PATTERN.matcher(s.trim()).matches()) {
                            throw new DomainException(
                                    HttpStatus.UNPROCESSABLE_ENTITY,
                                    "skill_slug_invalid",
                                    "slug",
                                    null);
                        }
                        slug = s.trim();
                    }
                    guide = text.substring(matcher.end());
                }
            }
        }
        validateGuide(guide);
        return new SkillDraft(name, description, guide, slug);
    }

    /**
     * 校验在线创建或发布版本时的 name、description 与 guide，返回规范化草稿。
     */
    public SkillDraft validateContent(String name, String description, String guide) {
        if (name == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_name_invalid", "name", null);
        }
        if (description == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_description_invalid",
                    "description",
                    null);
        }
        if (guide == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_guide_invalid", "guide", null);
        }
        if (containsDisallowedControlChar(name)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_name_invalid", "name", null);
        }
        String normalizedName = name.trim();
        if (normalizedName.isEmpty()
                || normalizedName.length() > SkillModels.MAX_SKILL_NAME_CHARACTERS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_name_invalid", "name", null);
        }
        if (containsDisallowedControlChar(description)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_description_invalid",
                    "description",
                    null);
        }
        String normalizedDesc = description.trim();
        if (normalizedDesc.isEmpty()
                || normalizedDesc.length() > SkillModels.MAX_SKILL_DESCRIPTION_CHARACTERS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_description_invalid",
                    "description",
                    null);
        }
        validateGuide(guide);
        return new SkillDraft(normalizedName, normalizedDesc, guide, null);
    }

    /**
     * 校验可选管理端 slug；为空返回 null 交由服务端派生。
     */
    public String validateOptionalAdminSlug(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (!SKILL_SLUG_PATTERN.matcher(normalized).matches()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_slug_invalid", "slug", null);
        }
        return normalized;
    }

    /**
     * 校验首页快捷应用引导语；为空返回 null。
     */
    public String validateStarterPrompt(String value) {
        if (value == null) {
            return null;
        }
        if (containsDisallowedControlChar(value)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_starter_prompt_invalid",
                    "starter_prompt",
                    null);
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > SkillModels.MAX_SKILL_STARTER_PROMPT_CHARACTERS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_starter_prompt_invalid",
                    "starter_prompt",
                    null);
        }
        return normalized;
    }

    /**
     * 校验版本标签；未提供时默认返回 v{ordinal}。
     */
    public String resolveVersionLabel(String label, int ordinal) {
        if (label == null || label.isBlank()) {
            return "v" + ordinal;
        }
        String normalized = label.trim();
        if (normalized.length() > SkillModels.MAX_VERSION_LABEL_CHARACTERS
                || containsAnyControlChar(normalized)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_version_label_invalid", "label", null);
        }
        return normalized;
    }

    /**
     * 将已校验 Markdown 正文构建为纯数据库持久化的清单 Map 与 UTF-8 SHA-256 摘要。
     */
    public Map<String, Object> buildMarkdownManifest(String slug, SkillDraft draft, String sha256) {
        byte[] guideBytes = draft.guide().getBytes(StandardCharsets.UTF_8);
        Map<String, Object> skillMdFile = new LinkedHashMap<>();
        skillMdFile.put("path", "SKILL.md");
        skillMdFile.put("size_bytes", guideBytes.length);
        skillMdFile.put("sha256", sha256);
        skillMdFile.put("text", true);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("version", 1);
        manifest.put("slug", slug);
        manifest.put("name", draft.name());
        manifest.put("description", draft.description());
        manifest.put("dependencies", List.of());
        manifest.put("guide", draft.guide());
        manifest.put("scripts", List.of());
        manifest.put("files", List.of(skillMdFile));
        return manifest;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String decodeUtf8WithOptionalBom(byte[] rawBytes) {
        int offset = 0;
        if (rawBytes.length >= 3
                && (rawBytes[0] & 0xFF) == 0xEF
                && (rawBytes[1] & 0xFF) == 0xBB
                && (rawBytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawBytes, offset, rawBytes.length - offset))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "skill_markdown_encoding_invalid",
                    "file",
                    null);
        }
    }

    private static void validateMarkdownText(String text) {
        if (containsDisallowedControlChar(text)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_text_invalid", "file", null);
        }
    }

    private static void validateGuide(String guide) {
        if (guide.trim().isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_guide_empty", "guide", null);
        }
        if (guide.length() > SkillModels.MAX_GUIDE_CHARACTERS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_guide_too_large", "guide", null);
        }
        if (containsDisallowedControlChar(guide)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_guide_invalid", "guide", null);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYamlMapping(String yamlText) {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(10);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        Object parsed;
        try {
            parsed = yaml.load(yamlText);
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_frontmatter_invalid", "file", null);
        }
        if (parsed == null) {
            return null;
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_frontmatter_invalid", "file", null);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "skill_frontmatter_invalid",
                        "file",
                        null);
            }
            if (!ALLOWED_METADATA_FIELDS.contains(key)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "skill_frontmatter_field_unsupported",
                        key,
                        null);
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String extractOptionalText(
            Map<String, Object> metadata, String field, int maxChars) {
        Object val = metadata.get(field);
        if (val == null) {
            return "";
        }
        if (!(val instanceof String s)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_" + field + "_invalid", field, null);
        }
        String trimmed = s.trim();
        if (trimmed.length() > maxChars || containsDisallowedControlChar(trimmed)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_" + field + "_invalid", field, null);
        }
        return trimmed;
    }

    static boolean containsDisallowedControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if ((ch < 32 && ch != '\n' && ch != '\r' && ch != '\t') || ch == 127) {
                return true;
            }
        }
        return false;
    }

    static boolean containsAnyControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 32 || ch == 127) {
                return true;
            }
        }
        return false;
    }
}
