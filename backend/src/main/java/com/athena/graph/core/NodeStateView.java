package com.athena.graph.core;

import java.util.Map;

public interface NodeStateView {

    Object get(String channelName);

    <T> T get(String channelName, Class<T> type);

    long versionOf(String channelName);

    Map<String, Object> inputPayload();

    Map<String, Object> snapshot();
}
