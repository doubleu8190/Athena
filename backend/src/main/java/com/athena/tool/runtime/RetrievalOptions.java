package com.athena.tool.runtime;

/**
 * 知识库检索运行时覆盖选项。
 */
public record RetrievalOptions(Integer topK, Boolean rerankEnabled, Double scoreThreshold) {

    public static final RetrievalOptions DEFAULT = new RetrievalOptions(null, null, null);
}
