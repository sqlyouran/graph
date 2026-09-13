package com.looptrip;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 第 9 章第 4 节课本回放：图上的暂停键——中断节点与快照恢复。
 * 覆盖四条业务轨迹（首次等待 / 满意结束 / 小修改续修 / 需求变化重开被拒）与三条红线：
 * 用户决定先进状态再选边、服务端快照跨进程可恢复且不重查、schemaVersion 不兼容明确拒绝。
 * 事实源、预检、事件记录沿用第 3 节回放测试的隔离基建，只把镜头对准 awaitUser 断点。
 */
class Chapter9InterruptResumeReplayTest {

    // ===================== 结构：图从 7 节点 14 边长成 8 节点 16 边 =====================

    @Test
    void awaitUserIsTheOnlyWaitingNodeAndGraphHasEightNodesSixteenEdges() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        GraphDefinition<GraphState> definition = new TravelGraphFactory(data, sink).build(
                state -> NodeResult.of(StateDelta.none()),
                state -> NodeResult.of(StateDelta.none()),
                state -> NodeResult.of(StateDelta.none()));

        // 多出的正是唯一等待点 awaitUser，以及它的进边（validate→awaitUser）和两条出边（→END / →generate）。
        assertThat(definition.isNode("awaitUser")).isTrue();
        assertThat(sizeOfPrivateCollection(definition, "nodes")).isEqualTo(8);
        assertThat(sizeOfPrivateCollection(definition, "edges")).isEqualTo(16);
    }

    // ===================== 轨迹①：提交 → validate 通过 → 停在 awaitUser =====================

    @Test
    void submitStopsAtAwaitUserWithSnapshotAndFourFactQueries() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        AtomicInteger generateCalls = new AtomicInteger();
        TravelPlanningEngine engine = travelEngine(input -> {
            generateCalls.incrementAndGet();
            return PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1);
        }, data, sink);

        TravelPlanningEngine.GraphRunOutcome outcome = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty());

        // 验收通过不再直接 END：停在唯一等待点，交回可展示方案 + 服务端快照（快照不外泄，见控制器层）。
        assertThat(outcome.response().status()).isEqualTo(PlanStatus.AWAITING_USER);
        assertThat(outcome.response().terminalState()).isEqualTo(PlanningTerminalState.AWAITING_USER);
        assertThat(outcome.response().plan()).isNotNull();
        assertThat(outcome.response().rounds()).hasSize(1);
        assertThat(outcome.snapshot()).isNotNull();
        assertThat(outcome.snapshot().node()).isEqualTo("awaitUser");
        assertThat(outcome.snapshot().compatible()).isTrue();
        assertThat(generateCalls).hasValue(1);
        assertThat(sink.count(PlanningEventType.FACT_QUERY_STARTED)).isEqualTo(4);
        assertThat(sink.count(PlanningEventType.AWAITING_USER)).isEqualTo(1);
        System.out.println("[轨迹①首次等待] 停在 " + outcome.snapshot().node()
                + " | 事实查询 " + sink.count(PlanningEventType.FACT_QUERY_STARTED)
                + " 次 | generate " + generateCalls.get() + " 次 | 状态=" + outcome.response().terminalState());
    }

    // ===================== 轨迹②：resume(accept) → END，事实不重查 =====================

    @Test
    void resumeAcceptGoesToEndWithoutRequeryingFacts() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        AtomicInteger generateCalls = new AtomicInteger();
        TravelPlanningEngine engine = travelEngine(input -> {
            generateCalls.incrementAndGet();
            return PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1);
        }, data, sink);

        GraphExecutionSnapshot snapshot = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty()).snapshot();
        TravelPlanningEngine.GraphRunOutcome accepted = engine.resume(snapshot, UserIntent.accept());

        // 满意直接收口到 END：不再进 generate、不再查事实，交付态 SUCCESS，快照随之消失。
        assertThat(accepted.response().terminalState()).isEqualTo(PlanningTerminalState.SUCCESS);
        assertThat(accepted.response().status()).isEqualTo(PlanStatus.COMPLETED);
        assertThat(accepted.snapshot()).isNull();
        assertThat(generateCalls).hasValue(1);
        assertThat(sink.count(PlanningEventType.FACT_QUERY_STARTED)).isEqualTo(4);
        assertThat(data.flights).hasValue(1);
        System.out.println("[轨迹②满意结束] 终态=" + accepted.response().terminalState()
                + " | 事实查询仍 " + sink.count(PlanningEventType.FACT_QUERY_STARTED)
                + " 次 | generate 仍 " + generateCalls.get() + " 次");
    }

    // ===================== 轨迹③：resume(revise) → generate 复用事实 → 再停 awaitUser =====================

    @Test
    void resumeReviseReentersGenerateReusingFactsThenWaitsAgain() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        AtomicInteger generateCalls = new AtomicInteger();
        TravelPlanningEngine engine = travelEngine(input -> {
            generateCalls.incrementAndGet();
            return PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1);
        }, data, sink);

        GraphExecutionSnapshot first = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty()).snapshot();
        assertThat(sink.count(PlanningEventType.FACT_QUERY_STARTED)).isEqualTo(4);
        assertThat(generateCalls).hasValue(1);

        TravelPlanningEngine.GraphRunOutcome revised = engine.resume(first, UserIntent.revise("第二天轻松一点"));

        // 小修改回到 generate 复用已有事实：又停回 awaitUser，事实一次没多查，机器返工轮次 +1。
        assertThat(revised.response().terminalState()).isEqualTo(PlanningTerminalState.AWAITING_USER);
        assertThat(revised.snapshot()).isNotNull();
        assertThat(revised.snapshot().node()).isEqualTo("awaitUser");
        assertThat(revised.response().rounds()).hasSize(2);
        assertThat(generateCalls).hasValue(2);
        assertThat(sink.count(PlanningEventType.FACT_QUERY_STARTED)).isEqualTo(4);
        assertThat(data.flights).hasValue(1);
        assertThat(sink.count(PlanningEventType.USER_DECISION)).isEqualTo(1);
        System.out.println("[轨迹③小修改续修] 又停在 " + revised.snapshot().node()
                + " | 轮次 " + revised.response().rounds().size() + " | generate " + generateCalls.get()
                + " 次 | 事实查询仍 " + sink.count(PlanningEventType.FACT_QUERY_STARTED) + " 次（复用不重查）");
    }

    // ============ 内外环解耦回归：内环 maxRounds 耗尽后，用户小修改仍能续修（须用真实护栏才复现） ============

    @Test
    void userRevisionIsNotBlockedByExhaustedInnerLoopMaxRounds() {
        // 关键：护栏必须非 null。生产正是靠 guardrailGuard 的 G4 强制 maxRounds；
        // 而隔离基建里 guardrail=null 会走 legacy satisfies 路径，只在"返工失败"时拦截，测不出这个耦合缺陷。
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        AtomicInteger generateCalls = new AtomicInteger();
        // Token/时限给到极大，确保只有 G4（轮次）这一条护栏参与判定。
        LoopGuardrail guardrail =
                new LoopGuardrail(new LoopGuardProperties(999_999, Duration.ofSeconds(600), 1.2, 2));
        TravelPlanningEngine engine = guardedEngine(input -> {
            generateCalls.incrementAndGet();
            return PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1);
        }, data, sink, guardrail);

        // maxRounds=1：首次规划一轮就通过、停在 awaitUser，此时机器内环预算已耗尽（账本恰好 1 条）。
        GraphExecutionSnapshot first = engine.planWithSnapshot(hangzhouMaxRounds(1), PlanningSeed.empty()).snapshot();
        assertThat(first).isNotNull();
        assertThat(first.node()).isEqualTo("awaitUser");
        assertThat(first.state().ledgerSnapshot().entries()).hasSize(1);
        assertThat(generateCalls).hasValue(1);

        // 用户小修改是外环修订：即便内环 maxRounds 已耗尽，也应重入 generate→validate→再停 awaitUser，
        // 而不是被 G4 挡成 GUARDED（修复前正是如此，且 beginResume 已先清快照，会话被误杀）。
        TravelPlanningEngine.GraphRunOutcome revised = engine.resume(first, UserIntent.revise("第二天轻松一点"));

        assertThat(revised.response().terminalState()).isEqualTo(PlanningTerminalState.AWAITING_USER);
        assertThat(revised.snapshot()).isNotNull();
        assertThat(revised.snapshot().node()).isEqualTo("awaitUser");
        assertThat(revised.response().rounds()).hasSize(2);
        assertThat(generateCalls).hasValue(2);
        // 外环这一轮复用已有事实，不重查。
        assertThat(sink.count(PlanningEventType.FACT_QUERY_STARTED)).isEqualTo(4);
        assertThat(data.flights).hasValue(1);
        System.out.println("[内外环解耦] 内环 maxRounds=1 耗尽后，小修改仍重入 generate 停在 "
                + revised.snapshot().node() + " | 轮次 " + revised.response().rounds().size()
                + " | 事实查询仍 " + sink.count(PlanningEventType.FACT_QUERY_STARTED) + " 次");
    }

    // ===================== 轨迹④：需求变化不走断点恢复，恢复接口明确拒绝 =====================

    @Test
    void resumeRestartIsRejectedSoFrontendStartsNewRequest() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        TravelPlanningEngine engine = travelEngine(
                input -> PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1), data, sink);
        GraphExecutionSnapshot snapshot = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty()).snapshot();

        // 出发地/日期/目的地/天数变化不允许复用旧事实：恢复接口拒绝，由前端按 RevisionPolicy 新建请求。
        assertThatThrownBy(() -> engine.resume(snapshot, UserIntent.restart("改成从北京出发")))
                .isInstanceOfSatisfying(PlanValidationException.class,
                        error -> assertThat(error.getMessage()).contains("需求变化"));
    }

    // ===================== 红线：schemaVersion 不兼容 / 无快照，一律明确拒绝 =====================

    @Test
    void incompatibleSchemaVersionIsRejected() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        TravelPlanningEngine engine = travelEngine(
                input -> PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1), data, sink);
        GraphExecutionSnapshot snapshot = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty()).snapshot();

        GraphExecutionSnapshot futureFormat =
                new GraphExecutionSnapshot(snapshot.node(), snapshot.state(), 99);
        assertThat(futureFormat.compatible()).isFalse();
        assertThatThrownBy(() -> engine.resume(futureFormat, UserIntent.accept()))
                .isInstanceOfSatisfying(PlanValidationException.class, error ->
                        assertThat(error.getMessage()).contains("不兼容").contains("99"));
    }

    @Test
    void nullSnapshotIsRejected() {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        TravelPlanningEngine engine = travelEngine(
                input -> PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1), data, sink);

        assertThatThrownBy(() -> engine.resume(null, UserIntent.accept()))
                .isInstanceOfSatisfying(PlanValidationException.class,
                        error -> assertThat(error.getMessage()).contains("没有可恢复的快照"));
    }

    // ===================== 跨进程：快照 JSON 往返后仍能恢复，事实随状态带回不重查 =====================

    @Test
    void snapshotSurvivesJsonRoundTripAndResumesWithoutRequery() throws Exception {
        CountingDataService data = new CountingDataService();
        RecordingSink sink = new RecordingSink();
        TravelPlanningEngine engine = travelEngine(
                input -> PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1), data, sink);
        GraphExecutionSnapshot snapshot = engine.planWithSnapshot(hangzhou(), PlanningSeed.empty()).snapshot();
        assertThat(snapshot).isNotNull();

        // 模拟进程重启：快照落成 JSON 再读回，GraphState 连同四路事实一并带回。
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        GraphExecutionSnapshot restored =
                mapper.readValue(mapper.writeValueAsString(snapshot), GraphExecutionSnapshot.class);
        assertThat(restored.node()).isEqualTo("awaitUser");
        assertThat(restored.schemaVersion()).isEqualTo(GraphExecutionSnapshot.CURRENT_SCHEMA_VERSION);
        assertThat(restored.compatible()).isTrue();
        assertThat(restored.state().facts().present()).isTrue();

        // 换一台"重启后"的全新引擎恢复：事实已在快照里，accept 直接收口，新引擎一次事实都没查。
        CountingDataService restartedData = new CountingDataService();
        RecordingSink restartedSink = new RecordingSink();
        TravelPlanningEngine restarted = travelEngine(
                input -> PlanGenerationResult.success(TestTripPlans.complete(3), "replay", 1),
                restartedData, restartedSink);

        TravelPlanningEngine.GraphRunOutcome outcome = restarted.resume(restored, UserIntent.accept());

        assertThat(outcome.response().terminalState()).isEqualTo(PlanningTerminalState.SUCCESS);
        assertThat(outcome.snapshot()).isNull();
        assertThat(restartedSink.count(PlanningEventType.FACT_QUERY_STARTED)).isZero();
        assertThat(restartedData.flights).hasValue(0);
        System.out.println("[跨进程恢复] 快照 JSON 往返后 accept 收口=" + outcome.response().terminalState()
                + " | 重启后新引擎事实查询 " + restartedSink.count(PlanningEventType.FACT_QUERY_STARTED)
                + " 次（快照带回事实，不重查）");
    }

    // ===================== 隔离基建（沿用第 3 节回放测试） =====================

    /** 计数版事实源：记录每路被查询的次数，用以证明恢复复用事实、不重查。 */
    private static final class CountingDataService extends TravelDataService {
        private final AtomicInteger flights = new AtomicInteger();
        private final AtomicInteger hotels = new AtomicInteger();
        private final AtomicInteger attractions = new AtomicInteger();
        private final AtomicInteger weather = new AtomicInteger();
        private final Set<String> failing = new java.util.HashSet<>();

        CountingDataService() {
            super(new ObjectMapper().findAndRegisterModules(), new DefaultResourceLoader());
            loadFacts();
        }

        void fail(String... sources) {
            failing.addAll(List.of(sources));
        }

        @Override
        public List<FlightFact> searchFlights(String origin, String destination) {
            flights.incrementAndGet();
            return failing.contains("flights") ? List.of() : super.searchFlights(origin, destination);
        }

        @Override
        public List<HotelFact> searchHotels(String destination, int maxPricePerNight) {
            hotels.incrementAndGet();
            return failing.contains("hotels") ? List.of() : super.searchHotels(destination, maxPricePerNight);
        }

        @Override
        public List<AttractionFact> searchAttractions(String destination) {
            attractions.incrementAndGet();
            return failing.contains("attractions") ? List.of() : super.searchAttractions(destination);
        }

        @Override
        public List<WeatherFact> queryWeather(String destination, String date) {
            weather.incrementAndGet();
            return failing.contains("weather") ? List.of() : super.queryWeather(destination, date);
        }
    }

    /** 隔离预检：本节只看断点恢复，预检恒可行，不与事实节点抢查询、也不提前拦截降级。 */
    private static final class AlwaysFeasiblePreflight extends TravelPlanPreflight {
        AlwaysFeasiblePreflight(TravelDataService data) {
            super(data);
        }

        @Override
        PreflightResult check(PlanRequest request) {
            return PreflightResult.feasible();
        }
    }

    /** 线程安全事件记录：事实节点在 tool-pool 线程发射，普通 ThreadLocal sink 收不到。 */
    private static final class RecordingSink implements PlanningEventSink {
        private final List<PlanningEvent> all = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public <T> T capture(List<PlanningEvent> events, java.util.function.Supplier<T> action) {
            return action.get();
        }

        @Override
        public void setRound(int round) {
        }

        @Override
        public void emit(PlanningEventType type, String message, Map<String, Object> details) {
            all.add(new PlanningEvent(all.size() + 1, 0, type, message, details));
        }

        long count(PlanningEventType type) {
            synchronized (all) {
                return all.stream().filter(event -> event.type() == type).count();
            }
        }
    }

    private TravelPlanningEngine travelEngine(PlanGenerator generator, TravelDataService data, RecordingSink sink) {
        TravelGraphFactory factory = new TravelGraphFactory(data, sink);
        return new TravelPlanningEngine(generator, new BasicContractReview(), TestTripPlans.constraintReviewer(),
                sink, new AlwaysFeasiblePreflight(data), null,
                new TechnicalRetryExecutor(millis -> {
                }), () -> false, factory);
    }

    /** 带真实护栏的引擎：复现生产路径（G4 由 guardrailGuard 强制），用以暴露内外环预算耦合。 */
    private TravelPlanningEngine guardedEngine(PlanGenerator generator, TravelDataService data, RecordingSink sink,
            LoopGuardrail guardrail) {
        TravelGraphFactory factory = new TravelGraphFactory(data, sink);
        return new TravelPlanningEngine(generator, new BasicContractReview(), TestTripPlans.constraintReviewer(),
                sink, new AlwaysFeasiblePreflight(data), guardrail,
                new TechnicalRetryExecutor(millis -> {
                }), () -> false, factory);
    }

    private PlanRequest hangzhou() {
        return new PlanRequest("上海", "杭州", LocalDate.of(2026, 10, 1), 3, 3000, 700, "轻松", 3);
    }

    private PlanRequest hangzhouMaxRounds(int maxRounds) {
        return new PlanRequest("上海", "杭州", LocalDate.of(2026, 10, 1), 3, 3000, 700, "轻松", maxRounds);
    }

    /** GraphDefinition 未暴露节点/边计数，只读私有集合大小以钉住"8 节点 16 边"这条结构承诺。 */
    private static int sizeOfPrivateCollection(GraphDefinition<GraphState> definition, String fieldName) {
        try {
            Field field = GraphDefinition.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            Object value = field.get(definition);
            if (value instanceof Map<?, ?> map) {
                return map.size();
            }
            if (value instanceof List<?> list) {
                return list.size();
            }
            throw new IllegalStateException("GraphDefinition." + fieldName + " 不是集合：" + value);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("读取 GraphDefinition." + fieldName + " 失败", exception);
        }
    }
}
