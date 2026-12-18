package com.athena.common;

import java.util.List;

/**
 * 文本向量化共享端口接口，供跨业务模块解耦调用远程 Embedding 能力。
 */
public interface TextEmbeddingPort {

    boolean isConfigured();

    List<float[]> embed(List<String> texts);

    /**
     * 在给定总预算内完成嵌入；timeoutMs 不大于 0 时使用实现自身默认超时。
     */
    default List<float[]> embed(List<String> texts, long timeoutMs) {
        return embed(texts);
    }
}
