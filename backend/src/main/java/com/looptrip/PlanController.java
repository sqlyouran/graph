package com.looptrip;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/plan")
public class PlanController {
    private final TravelPlanningEngine planningEngine;
    private final PlanningSessionStore sessions;
    private final SsePlanningEventSink sse;
    private final PlanningSessionContext sessionContext;
    private final RevisionPolicy revisionPolicy;
    private final Executor executor;
    private final PlanningChatServiceFacade chatService;
    private final PreferenceMemoryService preferenceMemory;
    private final PreferenceProperties preferenceProperties;
    private final PlanningIntentGate intentGate = new PlanningIntentGate();

    public PlanController(TravelPlanningEngine planningEngine) {
        this(planningEngine, null, null, null, null, Runnable::run, null, null, null);
    }

    @Autowired
    public PlanController(TravelPlanningEngine planningEngine, PlanningSessionStore sessions,
            SsePlanningEventSink sse, PlanningSessionContext sessionContext,
            RevisionPolicy revisionPolicy, Executor planningSessionExecutor,
            PlanningChatServiceFacade chatService,
            PreferenceMemoryService preferenceMemory, PreferenceProperties preferenceProperties) {
        this.planningEngine = planningEngine;
        this.sessions = sessions;
        this.sse = sse;
        this.sessionContext = sessionContext;
        this.revisionPolicy = revisionPolicy;
        this.executor = planningSessionExecutor;
        this.chatService = chatService;
        this.preferenceMemory = preferenceMemory;
        this.preferenceProperties = preferenceProperties;
    }

    public PlanController(TravelPlanningEngine engine, PlanningSessionStore sessions, SsePlanningEventSink sse,
            PlanningSessionContext context, RevisionPolicy policy, Executor executor) {
        this(engine, sessions, sse, context, policy, executor, null, null, null);
    }

    public PlanController(TravelPlanningEngine engine, PlanningSessionStore sessions, SsePlanningEventSink sse,
            PlanningSessionContext context, RevisionPolicy policy, Executor executor,
            PlanningChatServiceFacade chatService) {
        this(engine, sessions, sse, context, policy, executor, chatService, null, null);
    }

    public Object ask(PlanRequest request) {
        return ask(request, null);
    }

    @PostMapping("/ask")
    public Object ask(@RequestBody PlanRequest request,
            @RequestHeader(name = "X-User-Id", required = false) String userId) {
        if (sessions == null) return planningEngine.plan(request);
        PlanningSession session = sessions.create(request, resolveUserId(userId));
        sessions.start(session, false);
        execute(session, request, PlanningSeed.empty(), Map.of());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("sessionId", session.id()));
    }

    private String resolveUserId(String header) {
        if (header != null && !header.isBlank()) return header.trim();
        return preferenceProperties == null ? "course-demo-user" : preferenceProperties.defaultUser();
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        PlanningSession session = requireSession(id);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("sessionId", id);
        result.put("accepted", true);
        result.put("message", session.state() == PlanningSessionState.CLOSED
                ? "会话已结束，无需再次取消" : "取消请求已接收，正在收尾当前一轮");
        result.put("best", sessions.cancel(session));
        return result;
    }

    @PostMapping("/{id}/revisions")
    public ResponseEntity<Map<String, Object>> revise(@PathVariable String id,
            @RequestBody RevisionRequest revision) {
        PlanningSession session = requireSession(id);
        if (session.state() != PlanningSessionState.CLOSED) {
            throw new SessionOperationException(HttpStatus.CONFLICT, "SESSION_NOT_CLOSED",
                    "当前规划仍在运行，不能同时续修", "请等待当前规划结束后再提交修改");
        }
        RevisionDecision decision = revisionPolicy.apply(session.request(), revision);
        if (!decision.allowed()) {
            throw new SessionOperationException(HttpStatus.BAD_REQUEST, "REVISION_REJECTED",
                    decision.reason(), decision.suggestion());
        }
        PlanningVersion current = currentVersion(session);
        PlanningSeed seed = new PlanningSeed(current.plan(), current.problems());
        session.request(decision.request());
        sessions.start(session, true);
        sessions.publish(session, new PlanningSessionStore.PublicEvent(0, PlanningEventType.REVISION_STARTED,
                "续修请求已生效，正在基于版本 " + current.version() + " 继续规划",
                Map.of("version", current.version(), "requestDiff", decision.diff())));
        observePreference(session, decision.diff());
        execute(session, decision.request(), seed, decision.diff());
        return ResponseEntity.accepted().body(Map.of("sessionId", id, "state", session.state(),
                "message", "续修已开始", "basedOnVersion", current.version(),
                "eventOffset", Math.max(0, session.events().size() - 1)));
    }

    /**
     * 续修 diff 是偏好学习的唯一入口：观察→晋升判据→把结果挂到会话事件流上。
     * 学习失败不能拖垮续修本身，所以整段兜住。
     */
    private void observePreference(PlanningSession session, Map<String, Object> diff) {
        if (preferenceMemory == null || diff == null || diff.isEmpty()) return;
        try {
            PreferenceMemoryService.ObservationResult result =
                    preferenceMemory.observeRevision(session.userId(), session.id(), diff);
            for (PreferenceMemoryService.Observation observation : result.observations()) {
                Map<String, Object> details = new java.util.LinkedHashMap<>();
                details.put("candidateId", observation.candidateId());
                details.put("field", observation.field());
                details.put("decision", observation.decision().name());
                details.put("sessionCount", observation.sessionCount());
                if (observation.condition() != null) details.put("condition", observation.condition());
                details.put("content", observation.content());
                sessions.publish(session, new PlanningSessionStore.PublicEvent(0,
                        PlanningEventType.PREFERENCE_LEARNED, describe(observation), details));
            }
            for (PreferenceMemoryService.Forgotten forgotten : result.forgotten()) {
                sessions.publish(session, new PlanningSessionStore.PublicEvent(0,
                        PlanningEventType.PREFERENCE_FORGOTTEN, "偏好已遗忘：" + forgotten.content(),
                        Map.of("field", forgotten.field(), "content", forgotten.content(),
                                "forgetReason", forgotten.reason())));
            }
        } catch (RuntimeException exception) {
            sessions.publish(session, new PlanningSessionStore.PublicEvent(0,
                    PlanningEventType.PREFERENCE_LEARNED, "偏好学习跳过：" + exception.getMessage(), Map.of()));
        }
    }

    private String describe(PreferenceMemoryService.Observation observation) {
        return switch (observation.decision()) {
            case WAIT -> "观察到重复修改倾向（" + observation.sessionCount() + " 个会话），继续积累";
            case REJECT -> "修改方向不一致，不纳入偏好候选";
            case CONFIRM_WITH_CONDITION -> "发现带条件的偏好候选，等待用户确认";
            case CONFIRM_UNCONDITIONAL -> "发现稳定偏好候选，等待用户确认";
        };
    }

    @PostMapping("/{id}/rollback")
    public Map<String, Object> rollback(@PathVariable String id, @RequestParam int version) {
        PlanningSession session = requireSession(id);
        PlanResponse response = sessions.rollback(session, version);
        return Map.of("sessionId", id, "currentVersion", version, "response", response);
    }

    /**
     * awaitUser 断点恢复：满意→END，小修改→generate 复用事实。需求变化（出发地/日期/目的地/天数改变）
     * 不复用旧事实，恢复接口明确拒绝，页面按 RevisionPolicy 以新请求从 START → preflight 重跑。
     * 全程只回等待状态与可展示方案，快照/节点游标/内部状态一律不出服务端。
     */
    @PostMapping("/{id}/resume")
    public ResponseEntity<Map<String, Object>> resume(@PathVariable String id, @RequestBody ResumeRequest body) {
        PlanningSession session = requireSession(id);
        if (session.state() != PlanningSessionState.WAITING_USER) {
            throw new SessionOperationException(HttpStatus.CONFLICT, "SESSION_NOT_WAITING",
                    "当前会话不在等待用户决定的状态，不能提交决定", "只有停在等待点的方案才能恢复");
        }
        GraphExecutionSnapshot snapshot = session.snapshot();
        if (snapshot == null) {
            throw new SessionOperationException(HttpStatus.CONFLICT, "NO_SNAPSHOT",
                    "服务端没有可恢复的快照", "请重新发起规划");
        }
        UserIntent intent = toUserIntent(body);
        List<String> hardChanges = hardFieldChanges(snapshot.state().request(), body);
        if (intent.kind() == UserIntent.Kind.RESTART) {
            if (hardChanges.isEmpty()) {
                throw new SessionOperationException(HttpStatus.BAD_REQUEST, "NO_REQUIREMENT_CHANGE",
                        "未检测到出发地、日期、目的地或天数变化",
                        "需求没变请用“小修改”继续续修；确要重跑请直接新建行程");
            }
            throw new SessionOperationException(HttpStatus.BAD_REQUEST, "RESTART_REQUIRED",
                    "出发地、日期、目的地或天数变化不能复用旧事实，无法从断点恢复",
                    "请把它当作新需求重新发起规划（从 START → preflight 重跑）");
        }
        if (!hardChanges.isEmpty()) {
            throw new SessionOperationException(HttpStatus.BAD_REQUEST, "RESTART_REQUIRED",
                    "检测到" + String.join("、", hardChanges) + "变化，不能复用旧事实，无法从断点恢复",
                    "请把它当作新需求重新发起规划（从 START → preflight 重跑）");
        }
        sessions.beginResume(session, intent);
        int eventOffset = session.events().size();
        resumeAsync(session, snapshot, intent);
        return ResponseEntity.accepted().body(Map.of("sessionId", id, "state", session.state(),
                "decision", intent.kind().name(), "eventOffset", eventOffset,
                "message", intent.isRevise() ? "小修改已开始，复用已有事实续修" : "已确认满意，正在收尾"));
    }

    /** 服务端权威判道：比较页面当前硬字段与快照请求，返回变化的字段名；按钮只是快捷方式，不作为分类依据。 */
    private List<String> hardFieldChanges(PlanRequest request, ResumeRequest body) {
        List<String> changed = new ArrayList<>();
        if (body.origin() != null && !body.origin().isBlank() && !body.origin().equals(request.origin())) {
            changed.add("出发地");
        }
        if (body.destination() != null && !body.destination().isBlank() && !body.destination().equals(request.destination())) {
            changed.add("目的地");
        }
        if (body.startDate() != null && !body.startDate().isBlank() && !body.startDate().equals(request.startDate().toString())) {
            changed.add("出发日期");
        }
        if (body.days() != null && body.days() != request.days()) {
            changed.add("天数");
        }
        return changed;
    }

    private void resumeAsync(PlanningSession session, GraphExecutionSnapshot snapshot, UserIntent intent) {
        executor.execute(() -> {
            try {
                TravelPlanningEngine.GraphRunOutcome outcome = sessionContext.bind(session,
                        () -> sse.forSession(session, () -> planningEngine.resume(snapshot, intent)));
                finishOutcome(session, outcome, Map.of());
            } catch (RuntimeException exception) {
                PlanningStopReport report = new PlanningStopReport("TECHNICAL_FAILURE", "恢复规划失败",
                        exception.getMessage() == null ? "任务执行失败" : exception.getMessage(), "请稍后重试");
                PlanResponse failed = new PlanResponse(null, null, 0, PlanStatus.MAX_ROUNDS, report.reason(), 0,
                        List.of(report.reason()), List.of(), PlanningTerminalState.GUARDED, report);
                sessions.complete(session, failed, Map.of());
                sessions.publish(session, new PlanningSessionStore.PublicEvent(0,
                        PlanningEventType.GUARD_TRIGGERED, report.reason(), Map.of()));
            }
        });
    }

    /** 把前端决定映射为图恢复层的 UserIntent；非满意、非需求变化的一律按小修改续修处理。 */
    private UserIntent toUserIntent(ResumeRequest body) {
        String raw = body == null || body.decision() == null ? "" : body.decision().trim();
        String decision = raw.toLowerCase();
        String instruction = body == null || body.instruction() == null ? "" : body.instruction().trim();
        return switch (decision) {
            case "accept", "accepted", "ok", "满意" -> UserIntent.accept();
            case "restart", "需求变化", "重开" ->
                    UserIntent.restart(instruction.isEmpty() ? "需求变化" : instruction);
            default -> UserIntent.revise(instruction);
        };
    }

    @PostMapping("/{id}/chat")
    public PlanningChatResponse chat(@PathVariable String id, @RequestBody PlanningChatRequest request) {
        PlanningSession session = requireSession(id);
        if (chatService == null) return new PlanningChatResponse(PlanningIntentAction.UNKNOWN, Map.of(), "", PlanningChatDecision.UNRECOGNIZED, "聊天功能不可用", null);
        String utterance = request == null ? "" : request.utterance();
        if (request != null && request.confirmed() && session.pendingIntent() == null)
            return new PlanningChatResponse(PlanningIntentAction.UNKNOWN, Map.of(), "", PlanningChatDecision.CLARIFICATION_REQUIRED, "没有待确认的修改，请重新描述你的需求。", null);
        PlanningIntent intent = request != null && request.confirmed() && session.pendingIntent() != null
                ? session.pendingIntent() : chatService.recognize(utterance, session);
        sessions.publish(session, new PlanningSessionStore.PublicEvent(0, PlanningEventType.INTENT_RECOGNIZED,
                intent.echo(), Map.of("action", intent.action().name(), "slots", intent.slots(), "echo", intent.echo())));
        PlanningIntentGate.Result gate = intentGate.decide(intent, request != null && request.confirmed(), session);
        if (gate.decision() == PlanningChatDecision.UNRECOGNIZED || gate.decision() == PlanningChatDecision.CLARIFICATION_REQUIRED)
            return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), gate.decision(), gate.text(), null);
        if (!intent.action().dispatchesOperation())
            return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), PlanningChatDecision.NEW_SESSION_SUGGESTED, "请确认后用新行程开始规划。", null);
        if (intent.action() == PlanningIntentAction.ASK_QUESTION) return chatService.question(intent, session);
        if (intent.action() == PlanningIntentAction.ROLLBACK) {
            int version = ((Number) intent.slots().getOrDefault("rollbackVersion", Math.max(0, session.currentVersion() - 1))).intValue();
            if (version <= 0) return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), PlanningChatDecision.CLARIFICATION_REQUIRED, "当前没有可回滚的上一版方案。", null);
            return new PlanningChatResponse(intent.action(), Map.of("rollbackVersion", version), intent.echo(), PlanningChatDecision.EXECUTED, "已回滚到上一版方案。", rollback(id, version));
        }
        if (!request.confirmed()) {
            session.pendingIntent(intent);
            return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), gate.decision(), gate.text(), null);
        }
        session.pendingIntent(null);
        if (intent.action() == PlanningIntentAction.CANCEL) return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), PlanningChatDecision.EXECUTED, "已收到取消请求。", cancel(id));
        RevisionRequest revision = toRevision(intent, session.request());
        ResponseEntity<Map<String, Object>> response = revise(id, revision);
        return new PlanningChatResponse(intent.action(), intent.slots(), intent.echo(), PlanningChatDecision.EXECUTED, "修改已开始。", response.getBody());
    }

    private RevisionRequest toRevision(PlanningIntent intent, PlanRequest current) {
        Integer budget = number(intent.slots().get("budget"));
        Integer hotel = number(intent.slots().get("maxHotelPrice"));
        @SuppressWarnings("unchecked") List<String> places = (List<String>) intent.slots().get("mustVisit");
        String preferences = intent.action() == PlanningIntentAction.ADJUST_PACE
                ? current.preferences() + "；调整节奏，安排更宽松" : (String) intent.slots().get("preferences");
        return new RevisionRequest(budget, hotel, preferences, null, places, null, null, null);
    }
    private Integer number(Object value) { return value instanceof Number n ? n.intValue() : null; }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id) {
        PlanningSession session = requireSession(id);
        SseEmitter output = new SseEmitter(0L);
        BlockingQueue<PlanningSessionStore.PublicEvent> queue = sessions.subscribe(session);
        executor.execute(() -> {
            try {
                while (true) {
                    PlanningSessionStore.PublicEvent event = queue.poll(15, TimeUnit.SECONDS);
                    if (event == null) event = new PlanningSessionStore.PublicEvent(
                            0, PlanningEventType.HEARTBEAT, "", Map.of());
                    output.send(SseEmitter.event().data(event));
                    // 收尾或停在等待点都算这一段流结束：排空队列后关闭，前端据此展示方案或等待决定的入口。
                    if ((session.state() == PlanningSessionState.CLOSED
                            || session.state() == PlanningSessionState.WAITING_USER) && queue.isEmpty()) break;
                }
            } catch (Exception ignored) {
            } finally {
                sessions.unsubscribe(session, queue);
                output.complete();
            }
        });
        return output;
    }

    @GetMapping("/{id}")
    public Map<String, Object> snapshot(@PathVariable String id) {
        PlanningSession session = requireSession(id);
        Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
        snapshot.put("sessionId", id);
        snapshot.put("userId", session.userId());
        snapshot.put("state", session.state());
        snapshot.put("terminalState", session.terminalState());
        snapshot.put("events", session.events());
        snapshot.put("response", session.response() == null ? Map.of() : session.response());
        snapshot.put("versions", session.versions());
        snapshot.put("currentVersion", session.currentVersion());
        snapshot.put("awaitingDecision", session.state() == PlanningSessionState.WAITING_USER);
        snapshot.put("userRevisionCount", session.userRevisionCount());
        // 等待态判道基线：等待点不落 versions，页面拿这份当前请求 diff 硬字段，先行切换"需求变了"提示；
        // 权威判定仍在 resume 的 hardFieldChanges，这里只读暴露、不参与决策。
        snapshot.put("currentRequest", session.request());
        return snapshot;
    }

    private void execute(PlanningSession session, PlanRequest request, PlanningSeed seed,
            Map<String, Object> requestDiff) {
        executor.execute(() -> {
            try {
                TravelPlanningEngine.GraphRunOutcome outcome = sessionContext.bind(session,
                        () -> sse.forSession(session, () -> planningEngine.planWithSnapshot(request, seed)));
                finishOutcome(session, outcome, requestDiff);
            } catch (RuntimeException exception) {
                PlanningStopReport report = new PlanningStopReport("TECHNICAL_FAILURE", "规划服务暂时不可用",
                        exception.getMessage() == null ? "任务执行失败" : exception.getMessage(), "请稍后重试");
                PlanResponse failed = new PlanResponse(null, null, 0, PlanStatus.MAX_ROUNDS, report.reason(), 0,
                        List.of(report.reason()), List.of(), PlanningTerminalState.GUARDED, report);
                sessions.complete(session, failed, requestDiff);
                sessions.publish(session, new PlanningSessionStore.PublicEvent(0,
                        PlanningEventType.GUARD_TRIGGERED, report.reason(), Map.of()));
                sessions.persist(session);
            }
        });
    }

    /** 图执行产出收口：停在 awaitUser 就进等待态存快照，否则按终态收尾落版本。取消事件两条路径都要广播。 */
    private void finishOutcome(PlanningSession session, TravelPlanningEngine.GraphRunOutcome outcome,
            Map<String, Object> requestDiff) {
        PlanResponse response = outcome.response();
        if (response.terminalState() == PlanningTerminalState.CANCELLED) {
            sessions.publish(session, new PlanningSessionStore.PublicEvent(0, PlanningEventType.CANCELLED,
                    "当前轮已收尾，规划已取消", Map.of("hasBestPlan", response.plan() != null)));
        }
        if (outcome.snapshot() != null) {
            sessions.awaitUser(session, response, outcome.snapshot());
        } else {
            sessions.complete(session, response, requestDiff);
        }
    }

    private PlanningSession requireSession(String id) {
        PlanningSession session = sessions == null ? null : sessions.get(id);
        if (session == null) throw new SessionOperationException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND",
                "规划会话不存在或已过期", "请创建新的规划会话");
        return session;
    }

    private PlanningVersion currentVersion(PlanningSession session) {
        return session.versions().stream().filter(item -> item.version() == session.currentVersion()).findFirst()
                .orElseThrow(() -> new SessionOperationException(HttpStatus.CONFLICT, "NO_REVISION_SEED",
                        "当前会话还没有可用于续修的版本", "请先完成至少一轮规划"));
    }
}
