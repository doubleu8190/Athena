package com.athena.common;

import java.util.List;
import java.util.Locale;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class CommonUtils {

    private static final int MAX_EMAIL_LENGTH = 320;

    private CommonUtils() {
    }

    public static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 规范化可选邮箱：去除首尾空白、转小写并校验基本格式；无效或为空时返回 {@code null}。
     */
    public static String normalizeOptionalEmail(String email) {
        if (email == null) {
            return null;
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > MAX_EMAIL_LENGTH || !candidate.contains("@")) {
            return null;
        }
        return candidate;
    }

    /**
     * 若当前存在活跃事务同步则注册事务提交后回调，否则立即执行。
     */
    public static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    public static boolean containsControlChar(String value) {
        return containsControlChar(value, false);
    }

    public static boolean containsControlChar(String value, boolean allowWhitespaceControls) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (allowWhitespaceControls && (cp == '\n' || cp == '\r' || cp == '\t')) {
                continue;
            }
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
        }
        return false;
    }

    public static <T> List<T> copyNullableList(List<T> source) {
        return source == null ? null : List.copyOf(source);
    }
}
