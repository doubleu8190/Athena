package com.athena.graph.core;

public final class GraphConstants {

    public static final String START = "__START__";
    public static final String END = "__END__";
    public static final String ROOT_NAMESPACE = "";
    public static final String ROOT_PARENT_SENTINEL = "__ROOT__";

    public static final String TASK_COMPLETED_CHANNEL = "__task__";
    public static final String SEND_CHANNEL = "__send__";
    public static final String GOTO_CHANNEL = "__goto__";
    public static final String INTERRUPT_CHANNEL = "__interrupt__";
    public static final String PARENT_COMMAND_CHANNEL = "__parent_cmd__";

    private GraphConstants() {
    }
}
