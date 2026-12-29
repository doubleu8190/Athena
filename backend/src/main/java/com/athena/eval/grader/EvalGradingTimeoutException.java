package com.athena.eval.grader;

/** 评分阶段超出预算配置的 grading_timeout_seconds 时抛出的内部超时信号。 */
final class EvalGradingTimeoutException extends RuntimeException {

    EvalGradingTimeoutException() {
        super("eval_grading_timeout");
    }
}
