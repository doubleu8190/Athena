package com.athena.common;

import com.athena.web.DomainException;
import org.springframework.http.HttpStatus;

/**
 * 归档（ZIP）成员路径安全校验工具，阻断 Zip Slip（路径遍历、绝对路径、反斜杠与控制字符）。
 */
public final class ArchivePaths {

    private static final int SAFE_MEMBER_PATH_CHARACTERS = 240;

    private ArchivePaths() {
    }

    /**
     * 严格校验归档成员路径，返回去除尾部斜杠的规范相对路径（目录根节点返回空串）。
     */
    public static String validateMemberPath(String rawName, boolean isDirectory) {
        if (rawName == null || rawName.isEmpty() || rawName.length() > SAFE_MEMBER_PATH_CHARACTERS) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid");
        }
        if (hasIllegalPrefixOrSeparator(rawName)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid", null, rawName);
        }
        if (containsAnyControlChar(rawName)) {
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
        validatePathSegments(trimmed, rawName);
        return trimmed;
    }

    private static boolean hasIllegalPrefixOrSeparator(String rawName) {
        return rawName.contains("\\") || rawName.startsWith("/") || rawName.contains(":");
    }

    private static void validatePathSegments(String trimmed, String rawName) {
        for (String part : trimmed.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid", null, rawName);
            }
        }
    }

    private static boolean containsAnyControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }
}
