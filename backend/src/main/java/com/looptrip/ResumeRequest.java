package com.looptrip;

/**
 * awaitUser 断点恢复请求：用户在等待态做出的决定。
 * decision 取 accept / revise / restart（兼容中文"满意 / 小修改 / 需求变化"）；
 * instruction 是小修改的具体要求（如"第二天轻松一点"）。
 * origin/destination/startDate/days 是页面当前的硬字段，供服务端权威判道：
 * 分类以"硬字段是否相对快照请求变化"为准，按钮只是快捷方式，不作为依据。
 * 这是图恢复层的决定，与第七章会话聊天的 PlanningIntent 分工不同，不复用也不重写意图识别。
 */
public record ResumeRequest(String decision, String instruction, String origin, String destination,
        String startDate, Integer days) {
}
