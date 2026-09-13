package com.looptrip;

import java.util.Map;

/**
 * 图恢复层的用户决定：满意(ACCEPT)去 END，小修改(REVISE)回 generate 复用已有事实，
 * 需求变化(RESTART)不走恢复——由恢复接口拒绝，前端按 RevisionPolicy 新建请求。
 * 与会话层的 PlanningIntent 分工不同：这里只表达"从 awaitUser 断点往哪走"，不重写意图识别。
 */
public record UserIntent(Kind kind, String instruction, Map<String, Object> slots) {

    public enum Kind { ACCEPT, REVISE, RESTART }

    public UserIntent {
        kind = kind == null ? Kind.ACCEPT : kind;
        instruction = instruction == null ? "" : instruction;
        slots = slots == null ? Map.of() : Map.copyOf(slots);
    }

    public static UserIntent accept() {
        return new UserIntent(Kind.ACCEPT, "", Map.of());
    }

    public static UserIntent revise(String instruction) {
        return new UserIntent(Kind.REVISE, instruction, Map.of());
    }

    public static UserIntent revise(String instruction, Map<String, Object> slots) {
        return new UserIntent(Kind.REVISE, instruction, slots);
    }

    public static UserIntent restart(String reason) {
        return new UserIntent(Kind.RESTART, reason, Map.of());
    }

    public boolean isAccept() {
        return kind == Kind.ACCEPT;
    }

    public boolean isRevise() {
        return kind == Kind.REVISE;
    }
}
