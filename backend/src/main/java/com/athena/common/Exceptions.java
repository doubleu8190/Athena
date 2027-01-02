package com.athena.common;

/**
 * 异常链根因展开公共工具类。
 */
public final class Exceptions {

    private static final int MAX_CAUSE_DEPTH = 16;

    private Exceptions() {}

    /**
     * 沿 {@link Throwable#getCause()} 展开异常链并返回最深层根因（防循环引用，最多展开 {@value #MAX_CAUSE_DEPTH} 层）。
     *
     * @param error 顶层异常对象
     * @return 展开后的根因异常
     */
    public static Throwable unwrapCause(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current.getCause() != null
                && current.getCause() != current
                && depth < MAX_CAUSE_DEPTH) {
            current = current.getCause();
            depth++;
        }
        return current;
    }
}
