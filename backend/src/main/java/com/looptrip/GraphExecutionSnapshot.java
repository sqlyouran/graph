package com.looptrip;

/**
 * 图执行快照：awaitUser 停下那一刻的现场——停在哪个节点、当时的 GraphState、格式版本号。
 * 恢复时先验版本号：对不上就明确拒绝，绝不按旧格式硬猜（讲稿第七节 schemaVersion=99 被拒即此路径）。
 * 快照只存恢复必需的最小现场，事实（PlanningFacts）随 GraphState 一并带回，所以恢复不重查。
 */
public record GraphExecutionSnapshot(String node, GraphState state, int schemaVersion) {

    /** 当前快照格式版本；GraphState 字段结构变化时递增，旧快照随之被判为不兼容而拒绝恢复。 */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public static GraphExecutionSnapshot at(String node, GraphState state) {
        return new GraphExecutionSnapshot(node, state, CURRENT_SCHEMA_VERSION);
    }

    /** 版本一致才允许恢复；旧格式一律拒绝，不做有损猜测。 */
    public boolean compatible() {
        return schemaVersion == CURRENT_SCHEMA_VERSION;
    }
}
