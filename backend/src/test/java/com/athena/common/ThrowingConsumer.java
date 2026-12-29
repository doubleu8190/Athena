package com.athena.common;

/**
 * 支持抛出受检异常的单参数消费函数式接口，用于测试夹具回调。
 *
 * @param <T> 回调参数类型
 */
@FunctionalInterface
public interface ThrowingConsumer<T> {

    /**
     * 执行单参数回调逻辑。
     *
     * @param value 回调参数
     * @throws Exception 回调执行过程中抛出的任意异常
     */
    void accept(T value) throws Exception;
}
