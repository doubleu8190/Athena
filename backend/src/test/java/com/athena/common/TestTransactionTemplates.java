package com.athena.common;

import java.util.function.Consumer;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 单元测试专用的透传 {@link TransactionTemplate} 替身：在当前线程内直接执行事务回调。
 */
public final class TestTransactionTemplates {

    private TestTransactionTemplates() {}

    public static TransactionTemplate passthrough() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(new SimpleTransactionStatus());
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(new SimpleTransactionStatus());
            }
        };
    }
}
