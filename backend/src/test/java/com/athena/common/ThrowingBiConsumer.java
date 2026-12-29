package com.athena.common;

/**
 * 支持抛出受检异常的双参数消费函数式接口，用于测试夹具回调。
 *
 * @param <T> 第一个回调参数类型
 * @param <U> 第二个回调参数类型
 */
@FunctionalInterface
public interface ThrowingBiConsumer<T, U> {

    /**
     * 执行双参数回调逻辑。
     *
     * @param first  第一个回调参数
     * @param second 第二个回调参数
     * @throws Exception 回调执行过程中抛出的任意异常
     */
    void accept(T first, U second) throws Exception;
}
