package com.looptrip;

/** 节点执行结果：携带状态增量；interrupted=true 表示节点主动请求暂停等人，不是异常。 */
public record NodeResult(GraphDelta delta, boolean interrupted) {

    public static NodeResult of(GraphDelta delta) {
        return new NodeResult(delta, false);
    }

    /**
     * 主动暂停：合并完当前增量后停在本节点，等外部把新意图写回状态再从断点恢复。
     * delta 为 null，执行器合并前会判空，不会误改状态。
     */
    public static NodeResult interrupt() {
        return new NodeResult(null, true);
    }
}
