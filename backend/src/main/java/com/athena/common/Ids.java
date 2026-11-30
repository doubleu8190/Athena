package com.athena.common;

import java.util.UUID;

/**
 * 平台通用实体 ID 生成器（对齐 Athena_v2 common/ids.py）。
 */
public final class Ids {

    private Ids() {}

    /**
     * 生成带前缀的唯一标识符：{prefix}_{32位小写hex}；若前缀为空则返回 32 位小写 hex。
     */
    public static String newId(String prefix) {
        String hex = UUID.randomUUID().toString().replace("-", "");
        if (prefix == null || prefix.isEmpty()) {
            return hex;
        }
        return prefix + "_" + hex;
    }
}
