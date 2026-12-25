package com.athena.graph.core;

public interface StateUpcaster {

    String codecId();

    int sourceSchemaVersion();

    int targetSchemaVersion();

    byte[] upcast(byte[] rawBytes);
}
