package com.looptrip;

import java.util.List;

/** 一轮节点执行交回的增量：null 字段表示"不改"。 */
public record StateDelta(
        Integer round,
        Integer firstEventIndex,
        PlanGenerationInput lastGenerationInput,
        PlanGenerationResult lastGenerated,
        Long elapsedAdd,
        List<String> feedback,
        TripPlan previousPlan,
        PlanningRoundSnapshot bestRound,
        PlanningRoundSnapshot addRound,
        PlanningLedgerEntry addLedgerEntry,
        PreflightResult preflightStop,
        Boolean passed,
        PlanningFacts.FactSlot factSlot,
        Boolean coreFactsMissing,
        UserIntent userIntent,
        Boolean clearUserIntent) implements GraphDelta {

    public static StateDelta none() {
        return new StateDelta(null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null);
    }

    /** generate 起跑：推进轮次的同时消费掉驱动这次选边的用户决定，避免回到 awaitUser 被误判为"仍有新决定"。 */
    static StateDelta roundStarted(int round, int firstEventIndex, PlanGenerationInput input,
            PlanGenerationResult generated, long elapsedAdd) {
        return new StateDelta(round, firstEventIndex, input, generated, elapsedAdd,
                null, null, null, null, null, null, null, null, null, null, Boolean.TRUE);
    }

    static StateDelta preflightStopped(PreflightResult stop) {
        return new StateDelta(null, null, null, null, null, null, null, null, null, null, stop, null, null, null,
                null, null);
    }

    static StateDelta validated(List<String> feedback, TripPlan previousPlan, PlanningRoundSnapshot bestRound,
            PlanningRoundSnapshot addRound, PlanningLedgerEntry addLedgerEntry, boolean passed,
            boolean coreFactsMissing) {
        return new StateDelta(null, null, null, null, null, feedback, previousPlan,
                bestRound, addRound, addLedgerEntry, null, passed, null, coreFactsMissing, null, null);
    }

    static StateDelta factReported(PlanningFacts.FactSlot slot) {
        return new StateDelta(null, null, null, null, null, null, null, null, null, null, null, null, slot, null,
                null, null);
    }

    /**
     * awaitUser 断点恢复：写回用户决定用于选边。小修改时把用户指令当作下一轮的返工意见，
     * 事实（factSlot）不动，所以恢复走 generate 复用已有事实、不重查。
     */
    static StateDelta userDecision(UserIntent intent) {
        List<String> feedback = intent != null && intent.isRevise() && !intent.instruction().isEmpty()
                ? List.of(intent.instruction())
                : null;
        return new StateDelta(null, null, null, null, null, feedback,
                null, null, null, null, null, null, null, null, intent, null);
    }
}
