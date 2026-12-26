package com.athena.graph.core;

import java.util.Map;

public interface RunStreamNotifier {

    void publishInterruptEvent(String runId, Map<String, String> fields);
}
