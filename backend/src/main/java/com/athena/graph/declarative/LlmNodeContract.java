package com.athena.graph.declarative;

/**
 * 声明式 {@code llm_node} 共享的配置键名、输入键名与通道名契约。
 */
public final class LlmNodeContract {

    public static final String CFG_MODEL_PROFILE_ID = "model_profile_id";
    public static final String CFG_PROMPT_VERSION_ID = "prompt_version_id";
    public static final String CFG_INPUT_CHANNEL = "input_channel";
    public static final String CFG_INPUT_CHANNELS = "input_channels";
    public static final String CFG_OUTPUT_CHANNEL = "output_channel";
    public static final String CFG_REASONING_EFFORT = "reasoning_effort";
    public static final String CFG_MAX_INPUT_CHARS = "max_input_chars";
    public static final String CFG_OUTPUT_SCHEMA = "output_schema";
    public static final String CFG_PARSE_JSON_OUTPUT = "parse_json_output";
    public static final String CFG_STREAM_ENABLED = "stream_enabled";
    public static final String CFG_SYSTEM_PROMPT_INLINE = "system_prompt_inline";
    public static final String CFG_SYSTEM_PROMPT_VERSION_ID = "system_prompt_version_id";
    public static final String INPUT_OVERRIDE_PROMPT_VERSION_ID = "override_prompt_version_id";
    public static final String CHANNEL_PENDING_TOOL_CALLS = "pending_tool_calls";

    private LlmNodeContract() {}
}
