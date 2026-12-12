package com.athena.common.enums;

/**
 * 持久化及接口序列化的字符串编码枚举统一契约。
 */
public interface CodedEnum {

    /**
     * 返回与数据库及对外 API 协议一致的枚举字符串编码。
     */
    String value();
}
