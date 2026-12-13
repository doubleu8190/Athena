package com.athena.common;

import java.util.List;

/**
 * 检索分词共享端口接口，供跨业务模块解耦调用确定性中英文分词与查询词构造。
 */
public interface SearchTextTokenizer {

    List<String> tokenize(String text);

    String buildSearchDocumentText(String text);

    String buildQueryText(List<String> tokens);
}
