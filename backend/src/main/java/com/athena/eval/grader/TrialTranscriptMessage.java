package com.athena.eval.grader;

/** 送入 LLM Judge 的单条对话记录，content 包含文本、工具调用入参与工具结果出参的文本化表示。 */
public record TrialTranscriptMessage(String role, String content) {}
