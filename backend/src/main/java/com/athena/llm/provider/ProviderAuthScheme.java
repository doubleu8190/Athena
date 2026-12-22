package com.athena.llm.provider;

/**
 * 供应商驱动声明的单一确定 HTTP 认证头方案，避免多认证头叠加引发上游冲突。
 */
public enum ProviderAuthScheme {
    BEARER_TOKEN,
    X_API_KEY
}
