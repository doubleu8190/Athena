package com.athena.tool.service;

final class ApprovalRenderBudget {

    static final int MAX_LOOP_ITERATIONS = 100;
    static final int MAX_EXPRESSION_EVALUATIONS = 500;
    static final int MAX_OUTPUT_CHARS = 1000;
    static final int MAX_ARGUMENT_NODES = 512;
    static final int MAX_RESULT_NODES = 8192;
    static final int MAX_ARGUMENT_DEPTH = 12;

    private static final ThreadLocal<ApprovalRenderBudget> CURRENT = new ThreadLocal<>();

    private int loopIterations;
    private int expressionEvaluations;

    static ApprovalRenderBudget open() {
        ApprovalRenderBudget budget = new ApprovalRenderBudget();
        CURRENT.set(budget);
        return budget;
    }

    static ApprovalRenderBudget current() {
        ApprovalRenderBudget budget = CURRENT.get();
        if (budget == null) {
            throw new ApprovalTemplateEvaluationException("审批摘要渲染上下文缺失");
        }
        return budget;
    }

    static void close() {
        CURRENT.remove();
    }

    void consumeExpression() {
        if (++expressionEvaluations > MAX_EXPRESSION_EVALUATIONS) {
            throw new ApprovalRenderLimitException("审批摘要表达式求值次数超过限制");
        }
    }

    void consumeIterations(int count) {
        if (count < 0 || loopIterations + count > MAX_LOOP_ITERATIONS) {
            throw new ApprovalRenderLimitException("审批摘要循环次数超过限制");
        }
        loopIterations += count;
    }
}
