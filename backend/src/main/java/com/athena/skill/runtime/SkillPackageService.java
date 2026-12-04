package com.athena.skill.runtime;

import com.athena.common.Hashes;
import com.athena.sandbox.SandboxModels;
import com.athena.skill.model.SkillModels.PackageResource;
import com.athena.skill.model.SkillModels.SkillScriptDefinition;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import com.athena.skill.model.SkillModels;

/**
 * 企业 Skill ZIP 归档校验与对象存储服务（Zip Slip 防护、防压缩炸弹、SKILL.md 契约解析）。
 */
@Service
public class SkillPackageService {

    private static final Logger log = LoggerFactory.getLogger(SkillPackageService.class);

    private static final double DEFAULT_MAXIMUM_RATIO = 200.0;
    private static final double PER_ENTRY_MAX_RATIO = 1000.0;
    private static final int SAFE_MEMBER_PATH_CHARACTERS = 240;
    private static final Set<String> ALLOWED_ROOTS = Set.of("scripts", "templates", "references");
    private static final Set<String> ROOT_IGNORED_METADATA = Set.of("readme.md", "requirements.txt");
    private static final Set<String> TEXT_EXTENSIONS =
            Set.of(
                    ".md",
                    ".txt",
                    ".py",
                    ".sh",
                    ".bash",
                    ".js",
                    ".mjs",
                    ".cjs",
                    ".json",
                    ".yaml",
                    ".yml",
                    ".csv",
                    ".tsv",
                    ".html",
                    ".xml",
                    ".sql");
    private static final Pattern FRONTMATTER_PATTERN =
            Pattern.compile(
                    "\\A---[ \\t]*\\r?\\n(?<metadata>.*?)(?:\\r?\\n)---[ \\t]*(?:\\r?\\n|\\Z)",
                    Pattern.DOTALL);
    private static final Pattern SLUG_PATTERN =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$");

    private final ObjectStorageService objectStorageService;

    public SkillPackageService(ObjectStorageService objectStorageService) {
        this.objectStorageService = objectStorageService;
    }

    /**
     * 校验 ZIP 字节流并返回不可变包清单与 SHA-256 摘要。
     */
    public ValidatedSkillPackage validateZipBytes(byte[] zipBytes) {
        if (zipBytes == null || zipBytes.length == 0 || zipBytes.length > SkillModels.MAX_PACKAGE_ZIP_BYTES) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_too_large");
        }
        String packageSha256 = Hashes.sha256Hex(zipBytes);

        List<PackageResource> resources = new ArrayList<>();
        Set<String> normalizedPaths = new HashSet<>();
        byte[] skillMdBytes = null;
        int entityCount = 0;
        long totalUncompressed = 0;

        try (ZipInputStream zis =
                new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String path = validateMemberPath(entry.getName(), entry.isDirectory());
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }

                entityCount++;
                if (entityCount > SkillModels.MAX_PACKAGE_FILES) {
                    throw memberError("skill_package_file_count_exceeded", path);
                }

                // 实际流式读取并计数，防止伪造 ZipEntry.getSize() 绕过限制
                ByteArrayOutputStream entryOut = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                long entrySize = 0;
                while ((read = zis.read(buffer)) != -1) {
                    entrySize += read;
                    totalUncompressed += read;
                    if (entrySize > SkillModels.MAX_PACKAGE_FILE_BYTES) {
                        throw memberError("skill_file_too_large", path);
                    }
                    if (totalUncompressed > SkillModels.MAX_PACKAGE_UNCOMPRESSED_BYTES) {
                        throw memberError("skill_package_too_large", path);
                    }
                    entryOut.write(buffer, 0, read);
                }
                zis.closeEntry();

                long compressedSize = entry.getCompressedSize();
                if (entrySize > 0 && compressedSize > 0 && (double) entrySize / compressedSize > PER_ENTRY_MAX_RATIO) {
                    throw memberError("skill_zip_ratio_exceeded", path);
                }

                String[] segments = path.split("/");
                if (isIgnoredMetadata(segments)) {
                    continue;
                }

                String normalized = Normalizer.normalize(path, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
                if (!normalizedPaths.add(normalized)) {
                    throw memberError("skill_zip_path_duplicate", path);
                }
                validateManifestPath(path, segments);

                byte[] fileBytes = entryOut.toByteArray();
                if ("SKILL.md".equals(path)) {
                    skillMdBytes = fileBytes;
                }
                resources.add(
                        new PackageResource(
                                path,
                                entrySize,
                                Hashes.sha256Hex(fileBytes),
                                isTextResource(path)));
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_invalid");
        }

        if (resources.isEmpty() || skillMdBytes == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_entry_missing");
        }
        if ((double) totalUncompressed / zipBytes.length > DEFAULT_MAXIMUM_RATIO) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_ratio_exceeded");
        }

        return parseAndAssemblePackage(skillMdBytes, resources, packageSha256, zipBytes.length, totalUncompressed);
    }

    /**
     * 将已校验 ZIP 包上传至对象存储 skills/ 前缀下。
     */
    public void uploadPackage(String objectKey, byte[] zipBytes) {
        objectStorageService.putBytes(objectKey, zipBytes, "application/zip");
    }

    /**
     * 读取已存储的 ZIP 技能包流。
     */
    public InputStream openPackageStream(String objectKey) {
        return objectStorageService.getStream(objectKey);
    }

    /**
     * 事务失败时补偿清理已上传的对象存储文件。
     */
    public void deletePackageQuietly(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            objectStorageService.delete(objectKey);
        } catch (Exception e) {
            log.warn("skill_package_cleanup_failed object_key={}", objectKey, e);
        }
    }

    private ValidatedSkillPackage parseAndAssemblePackage(
            byte[] skillMdBytes,
            List<PackageResource> resources,
            String packageSha256,
            long zipSize,
            long uncompressedSize) {
        String text = new String(skillMdBytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        if (MarkdownSkillParser.containsDisallowedControlChar(text)) {
            throw memberError("skill_text_invalid", "SKILL.md");
        }
        Matcher matcher = FRONTMATTER_PATTERN.matcher(text);
        if (!matcher.find()) {
            throw memberError("skill_frontmatter_missing", "SKILL.md");
        }
        Map<String, Object> metadata = loadPackageYaml(matcher.group("metadata"));
        String guide = text.substring(matcher.end());
        if (guide.length() > SkillModels.MAX_GUIDE_CHARACTERS) {
            throw memberError("skill_guide_too_large", "SKILL.md");
        }

        String name = requiredText(metadata, "name", SkillModels.MAX_SKILL_NAME_CHARACTERS);
        String description =
                requiredText(metadata, "description", SkillModels.MAX_SKILL_DESCRIPTION_CHARACTERS);
        String slug = requiredText(metadata, "slug", 64);
        if (!SLUG_PATTERN.matcher(slug).matches()) {
            throw memberError("skill_slug_invalid", "SKILL.md");
        }

        List<SkillScriptDefinition> scripts = parseScripts(metadata.get("scripts"));
        List<String> dependencies = parseDependencies(metadata.get("dependencies"));

        // 校验声明脚本必须在归档文件清单中存在且无重复路径
        Set<String> filePaths = new HashSet<>();
        for (PackageResource r : resources) {
            filePaths.add(r.path());
        }
        Set<String> scriptPaths = new HashSet<>();
        for (SkillScriptDefinition s : scripts) {
            if (!scriptPaths.add(s.path())) {
                throw memberError("skill_script_duplicate", "SKILL.md");
            }
            if (!filePaths.contains(s.path())) {
                throw memberError("skill_script_missing", "SKILL.md");
            }
        }

        List<Map<String, Object>> scriptMaps = new ArrayList<>();
        for (SkillScriptDefinition s : scripts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", s.path());
            m.put("label", s.label());
            m.put("purpose", s.purpose());
            m.put("parameters", s.parameters());
            scriptMaps.add(m);
        }
        List<Map<String, Object>> fileMaps = new ArrayList<>();
        for (PackageResource r : resources) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", r.path());
            m.put("size_bytes", r.sizeBytes());
            m.put("sha256", r.sha256());
            m.put("text", r.text());
            fileMaps.add(m);
        }

        Map<String, Object> manifestMap = new LinkedHashMap<>();
        manifestMap.put("version", 1);
        manifestMap.put("slug", slug);
        manifestMap.put("name", name);
        manifestMap.put("description", description);
        manifestMap.put("dependencies", dependencies);
        manifestMap.put("guide", guide);
        manifestMap.put("scripts", scriptMaps);
        manifestMap.put("files", fileMaps);

        return new ValidatedSkillPackage(
                slug,
                name,
                description,
                guide,
                List.copyOf(dependencies),
                List.copyOf(scripts),
                List.copyOf(resources),
                manifestMap,
                packageSha256,
                zipSize,
                uncompressedSize);
    }

    /**
     * 严格校验 ZIP 成员路径，阻断 Zip Slip（路径遍历、绝对路径、反斜杠、控制字符）。
     */
    public static String validateMemberPath(String rawName, boolean isDirectory) {
        if (rawName == null || rawName.isEmpty() || rawName.length() > SAFE_MEMBER_PATH_CHARACTERS) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid");
        }
        if (rawName.contains("\\") || rawName.startsWith("/") || rawName.contains(":")) {
            throw memberError("skill_zip_path_invalid", rawName);
        }
        if (MarkdownSkillParser.containsAnyControlChar(rawName)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid");
        }
        String trimmed = isDirectory && rawName.endsWith("/")
                ? rawName.substring(0, rawName.length() - 1)
                : rawName;
        if (trimmed.isEmpty()) {
            if (isDirectory) {
                return "";
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid");
        }
        String[] parts = trimmed.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw memberError("skill_zip_path_invalid", rawName);
            }
        }
        return trimmed;
    }

    private static boolean isIgnoredMetadata(String[] segments) {
        if (segments.length == 0) {
            return true;
        }
        if ("__MACOSX".equals(segments[0])) {
            return true;
        }
        if (segments.length == 1 && ROOT_IGNORED_METADATA.contains(segments[0].toLowerCase(Locale.ROOT))) {
            return true;
        }
        for (String seg : segments) {
            if (".DS_Store".equals(seg) || seg.startsWith("._")) {
                return true;
            }
        }
        return false;
    }

    private static void validateManifestPath(String path, String[] segments) {
        if (segments.length == 1) {
            if (!"SKILL.md".equals(path)) {
                throw memberError("skill_zip_path_unsupported", path);
            }
            return;
        }
        if (!ALLOWED_ROOTS.contains(segments[0])) {
            throw memberError("skill_zip_path_unsupported", path);
        }
    }

    private static boolean isTextResource(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        for (String ext : TEXT_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> loadPackageYaml(String yamlText) {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(30);
        options.setNestingDepthLimit(15);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        Object parsed;
        try {
            parsed = yaml.load(yamlText);
        } catch (Exception e) {
            throw memberError("skill_frontmatter_invalid", "SKILL.md");
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw memberError("skill_frontmatter_invalid", "SKILL.md");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() instanceof String key) {
                result.put(key, entry.getValue());
            }
        }
        return result;
    }

    private static String requiredText(Map<String, Object> metadata, String key, int maxLen) {
        Object val = metadata.get(key);
        if (!(val instanceof String s)) {
            throw memberError("skill_" + key + "_invalid", "SKILL.md");
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty()
                || trimmed.length() > maxLen
                || MarkdownSkillParser.containsDisallowedControlChar(trimmed)) {
            throw memberError("skill_" + key + "_invalid", "SKILL.md");
        }
        return trimmed;
    }

    @SuppressWarnings("unchecked")
    private static List<SkillScriptDefinition> parseScripts(Object rawScripts) {
        if (rawScripts == null) {
            return List.of();
        }
        if (!(rawScripts instanceof List<?> list)) {
            throw memberError("skill_scripts_invalid", "SKILL.md");
        }
        List<SkillScriptDefinition> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                throw memberError("skill_scripts_invalid", "SKILL.md");
            }
            Map<String, Object> m = (Map<String, Object>) rawMap;
            String path = m.get("path") instanceof String s ? s.trim() : "";
            String label = m.get("label") instanceof String s ? s.trim() : "";
            String purpose = m.get("purpose") instanceof String s ? s.trim() : "";
            if (!SandboxModels.isSupportedScriptPath(path)) {
                throw memberError("skill_script_path_invalid", "SKILL.md");
            }
            if (label.isEmpty() || label.length() > 160 || purpose.isEmpty() || purpose.length() > 1000) {
                throw memberError("skill_scripts_invalid", "SKILL.md");
            }
            Map<String, Object> params =
                    m.get("parameters") instanceof Map<?, ?> p
                            ? (Map<String, Object>) p
                            : Map.of("type", "object", "properties", Map.of());
            Object typeVal = params.getOrDefault("type", "object");
            if (!"object".equals(typeVal)) {
                throw memberError("skill_parameter_schema_invalid", "SKILL.md");
            }
            result.add(new SkillScriptDefinition(path, label, purpose, params));
        }
        return result;
    }

    private static List<String> parseDependencies(Object rawDeps) {
        if (rawDeps == null) {
            return List.of();
        }
        if (!(rawDeps instanceof List<?> list)) {
            throw memberError("skill_dependencies_invalid", "SKILL.md");
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank() || s.length() > 256) {
                throw memberError("skill_dependencies_invalid", "SKILL.md");
            }
            result.add(s.trim());
        }
        return result;
    }

    private static DomainException memberError(String code, String memberPath) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code, null, memberPath);
    }
}
