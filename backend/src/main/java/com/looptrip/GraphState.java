package com.looptrip;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 贯穿全程的随身工单：不可变，节点只读，变化一律经 StateDelta 合并。
 * 字段级 Jackson 可见性 + @JsonCreator：快照要跨进程持久化，而本类 getter 不全（seed/guardrailAbsent/ledgerEntries
 * 无对应 getter），故按字段序列化、按构造器反序列化，保证 GraphState 无损往返。
 */
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY,
        getterVisibility = JsonAutoDetect.Visibility.NONE,
        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public final class GraphState implements GraphStateContract<GraphState> {

    private final PlanRequest request;
    private final PlanningSeed seed;
    private final boolean guardrailAbsent;
    private final int round;
    private final int firstEventIndex;
    private final List<PlanningRoundSnapshot> rounds;
    private final List<PlanningLedgerEntry> ledgerEntries;
    private final List<String> feedback;
    private final TripPlan previousPlan;
    private final PlanningRoundSnapshot bestRound;
    private final long totalElapsedMs;
    private final PreflightResult preflightStop;
    private final Boolean passed;
    private final PlanGenerationInput lastGenerationInput;
    private final PlanGenerationResult lastGenerated;
    private final PlanningFacts facts;
    private final Boolean coreFactsMissing;
    private final UserIntent userIntent;

    @JsonCreator
    private GraphState(@JsonProperty("request") PlanRequest request,
            @JsonProperty("seed") PlanningSeed seed,
            @JsonProperty("guardrailAbsent") boolean guardrailAbsent,
            @JsonProperty("round") int round,
            @JsonProperty("firstEventIndex") int firstEventIndex,
            @JsonProperty("rounds") List<PlanningRoundSnapshot> rounds,
            @JsonProperty("ledgerEntries") List<PlanningLedgerEntry> ledgerEntries,
            @JsonProperty("feedback") List<String> feedback,
            @JsonProperty("previousPlan") TripPlan previousPlan,
            @JsonProperty("bestRound") PlanningRoundSnapshot bestRound,
            @JsonProperty("totalElapsedMs") long totalElapsedMs,
            @JsonProperty("preflightStop") PreflightResult preflightStop,
            @JsonProperty("passed") Boolean passed,
            @JsonProperty("lastGenerationInput") PlanGenerationInput lastGenerationInput,
            @JsonProperty("lastGenerated") PlanGenerationResult lastGenerated,
            @JsonProperty("facts") PlanningFacts facts,
            @JsonProperty("coreFactsMissing") Boolean coreFactsMissing,
            @JsonProperty("userIntent") UserIntent userIntent) {
        this.request = request;
        this.seed = seed;
        this.guardrailAbsent = guardrailAbsent;
        this.round = round;
        this.firstEventIndex = firstEventIndex;
        this.rounds = rounds == null ? List.of() : rounds;
        this.ledgerEntries = ledgerEntries == null ? List.of() : ledgerEntries;
        this.feedback = feedback == null ? List.of() : feedback;
        this.previousPlan = previousPlan;
        this.bestRound = bestRound;
        this.totalElapsedMs = totalElapsedMs;
        this.preflightStop = preflightStop;
        this.passed = passed;
        this.lastGenerationInput = lastGenerationInput;
        this.lastGenerated = lastGenerated;
        this.facts = facts == null ? PlanningFacts.empty() : facts;
        this.coreFactsMissing = coreFactsMissing;
        this.userIntent = userIntent;
    }

    static GraphState initial(PlanRequest request, PlanningSeed seed, boolean guardrailAbsent) {
        return new GraphState(request, seed, guardrailAbsent, 0, 0, List.of(), List.of(),
                seed.feedback(), seed.previousPlan(), null, 0, null, null, null, null, PlanningFacts.empty(), null, null);
    }

    @Override
    public GraphState apply(GraphDelta delta) {
        if (!(delta instanceof StateDelta d)) {
            return this;
        }
        return new GraphState(
                request,
                seed,
                guardrailAbsent,
                d.round() != null ? d.round() : round,
                d.firstEventIndex() != null ? d.firstEventIndex() : firstEventIndex,
                d.addRound() != null ? appended(rounds, d.addRound()) : rounds,
                d.addLedgerEntry() != null ? appended(ledgerEntries, d.addLedgerEntry()) : ledgerEntries,
                d.feedback() != null ? d.feedback() : feedback,
                d.previousPlan() != null ? d.previousPlan() : previousPlan,
                d.bestRound() != null ? d.bestRound() : bestRound,
                totalElapsedMs + (d.elapsedAdd() != null ? d.elapsedAdd() : 0L),
                d.preflightStop() != null ? d.preflightStop() : preflightStop,
                d.passed() != null ? d.passed() : passed,
                d.lastGenerationInput() != null ? d.lastGenerationInput() : lastGenerationInput,
                d.lastGenerated() != null ? d.lastGenerated() : lastGenerated,
                d.factSlot() != null ? facts.with(d.factSlot()) : facts,
                d.coreFactsMissing() != null ? d.coreFactsMissing() : coreFactsMissing,
                Boolean.TRUE.equals(d.clearUserIntent()) ? null
                        : (d.userIntent() != null ? d.userIntent() : userIntent));
    }

    @Override
    public boolean satisfies(String fromNode, String condition) {
        switch (fromNode) {
            case "START":
            case "generate":
                if (condition.equals("always")) return true;
                break;
            case "preflight":
                if (condition.equals("feasible")) return preflightStop == null;
                if (condition.equals("infeasible")) return preflightStop != null;
                break;
            case "validate":
                boolean legacyMaxRounds = guardrailAbsent && round >= request.maxRounds();
                boolean coreMissing = Boolean.TRUE.equals(coreFactsMissing);
                if (condition.equals("accepted")) return Boolean.TRUE.equals(passed);
                if (condition.equals("cannot_deliver"))
                    return Boolean.FALSE.equals(passed) && (legacyMaxRounds || coreMissing);
                if (condition.equals("needs_revision"))
                    return Boolean.FALSE.equals(passed) && !legacyMaxRounds && !coreMissing;
                break;
            case "awaitUser":
                // 断点选边只看写回的用户决定：满意去 END，小修改回 generate 复用事实；
                // 需求变化不在此选边——由恢复接口拒绝，前端按 RevisionPolicy 新建请求。
                if (condition.equals("accept")) return userIntent != null && userIntent.isAccept();
                if (condition.equals("revise")) return userIntent != null && userIntent.isRevise();
                break;
            default:
                throw new IllegalStateException("未知的选边起点节点：" + fromNode);
        }
        throw new IllegalStateException("节点 " + fromNode + " 不认识边条件：" + condition);
    }

    private static <T> List<T> appended(List<T> source, T item) {
        List<T> copy = new ArrayList<>(source);
        copy.add(item);
        return List.copyOf(copy);
    }

    public PlanRequest request() {
        return request;
    }

    public int round() {
        return round;
    }

    public int firstEventIndex() {
        return firstEventIndex;
    }

    public List<PlanningRoundSnapshot> rounds() {
        return rounds;
    }

    public PlanningLedgerSnapshot ledgerSnapshot() {
        return new PlanningLedgerSnapshot(ledgerEntries);
    }

    public List<String> feedback() {
        return feedback;
    }

    public TripPlan previousPlan() {
        return previousPlan;
    }

    public PlanningRoundSnapshot bestRound() {
        return bestRound;
    }

    public long totalElapsedMs() {
        return totalElapsedMs;
    }

    public PreflightResult preflightStop() {
        return preflightStop;
    }

    public PlanGenerationInput lastGenerationInput() {
        return lastGenerationInput;
    }

    public PlanGenerationResult lastGenerated() {
        return lastGenerated;
    }

    public PlanningFacts facts() {
        return facts;
    }

    public boolean coreFactsMissing() {
        return Boolean.TRUE.equals(coreFactsMissing);
    }

    public UserIntent userIntent() {
        return userIntent;
    }
}
