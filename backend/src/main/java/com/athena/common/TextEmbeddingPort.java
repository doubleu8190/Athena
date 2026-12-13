package com.athena.common;

import java.util.List;

/**
 * 文本向量化共享端口接口，供跨业务模块解耦调用远程 Embedding 能力。
 */
public interface TextEmbeddingPort {

    boolean isConfigured();

    List<float[]> embed(List<String> texts);
}
