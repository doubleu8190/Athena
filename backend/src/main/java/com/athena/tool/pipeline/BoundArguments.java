package com.athena.tool.pipeline;

import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * 身份参数绑定结果值对象。
 *
 * @param ok           绑定是否成功
 * @param arguments    绑定后的生效参数映射；失败时为空映射
 * @param lockedFields 审批编辑阶段禁止修改的锁定字段集合；失败时为空集合
 * @param errorCode    绑定失败时的稳定错误码；成功时为 {@code null}
 * @param errorMessage 绑定失败时的错误说明；成功时为 {@code null}
 */
public record BoundArguments(
        boolean ok,
        Map<String, Object> arguments,
        Set<String> lockedFields,
        @Nullable String errorCode,
        @Nullable String errorMessage) {

    /**
     * 构造绑定成功的结果对象。
     *
     * @param arguments    绑定后的生效参数映射
     * @param lockedFields 禁止人工修订的锁定字段集合
     * @return 成功的绑定结果
     */
    public static BoundArguments ok(Map<String, Object> arguments, Set<String> lockedFields) {
        return new BoundArguments(true, arguments, lockedFields, null, null);
    }

    /**
     * 构造绑定失败的结果对象。
     *
     * @param errorCode    稳定错误码
     * @param errorMessage 错误说明
     * @return 失败的绑定结果
     */
    public static BoundArguments error(String errorCode, String errorMessage) {
        return new BoundArguments(false, Map.of(), Set.of(), errorCode, errorMessage);
    }
}
