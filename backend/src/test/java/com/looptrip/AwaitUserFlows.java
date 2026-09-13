package com.looptrip;

/**
 * 第 9 章第 4 节之后，图会在 awaitUser 停下等用户决定，plan() 不再直接走到 END。
 * 早于本节编写的回放测试要验证的仍是"一次通过 = 成功交付"，因此这里替用户点一次"满意"，
 * 用「提交 → 断点恢复(accept)」两步把流程收到 END，恢复旧断言语义，同时顺带覆盖 accept 恢复路径。
 * 预检失败、护栏停机、取消等根本没有停在等待点的终态，快照为 null，原样返回。
 */
final class AwaitUserFlows {
    private AwaitUserFlows() {
    }

    static PlanResponse planThenAccept(TravelPlanningEngine engine, PlanRequest request) {
        return planThenAccept(engine, request, PlanningSeed.empty());
    }

    static PlanResponse planThenAccept(TravelPlanningEngine engine, PlanRequest request, PlanningSeed seed) {
        TravelPlanningEngine.GraphRunOutcome outcome = engine.planWithSnapshot(request, seed);
        return outcome.snapshot() == null
                ? outcome.response()
                : engine.resume(outcome.snapshot(), UserIntent.accept()).response();
    }
}
