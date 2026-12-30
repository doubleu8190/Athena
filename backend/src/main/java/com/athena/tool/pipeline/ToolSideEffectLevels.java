package com.athena.tool.pipeline;

import org.springframework.lang.Nullable;

import java.util.Locale;
import java.util.Set;

/** 工具副作用等级与账本公共媒体类型常量。 */
public final class ToolSideEffectLevels {

    public static final String READ = "read";
    public static final String WRITE = "write";
    public static final String HIGH = "high";
    public static final String EXTERNAL_WRITE = "external_write";
    public static final String UNKNOWN = "unknown";
    public static final String MEDIA_TYPE_TEXT_PLAIN = "text/plain";

    public static final Set<String> HIGH_RISK_LEVELS = Set.of(WRITE, HIGH, EXTERNAL_WRITE, UNKNOWN);

    private ToolSideEffectLevels() {}

    /**
     * 判断给定副作用等级是否属于高风险集合。
     *
     * @param sideEffectLevel 副作用等级字符串
     * @return 属于高风险返回 true，否则返回 false
     */
    public static boolean isHighRisk(@Nullable String sideEffectLevel) {
        return sideEffectLevel != null
                && HIGH_RISK_LEVELS.contains(sideEffectLevel.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 判断工具是否声明为只读。
     *
     * @param sideEffectLevel 副作用等级字符串
     * @return 只读工具返回 true
     */
    public static boolean isReadOnly(@Nullable String sideEffectLevel) {
        return sideEffectLevel != null
                && READ.equals(sideEffectLevel.trim().toLowerCase(Locale.ROOT));
    }
}
