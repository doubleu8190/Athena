package com.athena.graph.core;

public class InvalidConcurrentUpdateException extends RuntimeException {

    private final String channelName;
    private final int writeCount;

    public InvalidConcurrentUpdateException(String channelName, int writeCount) {
        super(
                "Channel '"
                        + channelName
                        + "' received "
                        + writeCount
                        + " concurrent writes in a single superstep");
        this.channelName = channelName;
        this.writeCount = writeCount;
    }

    public String channelName() {
        return channelName;
    }

    public int writeCount() {
        return writeCount;
    }
}
