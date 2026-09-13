继续改现在这个 LoopTrip 工程。先读 LightGraph、TravelPlanningEngine、
PlanningSessionStore、PlanController 和 RevisionPolicy，沿用现有包结构、事件和测试。

基于当前7节点14边执行图和 PlanningSession 持久化做增量改造：
1. 增加唯一等待节点 awaitUser，最终保持8个业务节点、16条边；
2. validate 通过后进入 awaitUser，不再直接到 END；
3. awaitUser 没有新意图时返回 interrupt；LightGraph 先合并增量，再保存包含
   当前节点、GraphState、schemaVersion 的服务端快照，并返回 awaitingUser；
4. API 只返回等待状态和允许展示的方案，不得暴露快照、节点游标、工具原始结果或半成品；
5. resume(snapshot, userIntent) 必须先把新意图写入 GraphState，再重新进入
   awaitUser 选边：满意去 END，小范围修改去 generate，并复用已有事实；
6. 出发地、日期、目的地或天数改变时，不允许复用旧事实；恢复接口明确拒绝，
   页面按现有 RevisionPolicy 新建请求，从 START → preflight 执行；
7. 机器返工轮次与用户修订次数分开记录，等待时间不计入模型执行超时；
8. 沿用现有 JSON、原子写入和启动恢复；旧文件没有 snapshot 时按首次请求处理，
   未知 schemaVersion 明确拒绝。

实现前先给出“首次等待、满意结束、小修改续修、需求变化重开”四条业务轨迹，
再说明快照字段和恢复顺序，确认后实现。完成后验证服务重启后仍能恢复、
满意和小修改都不重查事实、客户端无内部状态泄漏。不要重写意图识别、
RevisionPolicy、版本链或偏好管道，不增加多等待点、嵌套中断和自动超时。