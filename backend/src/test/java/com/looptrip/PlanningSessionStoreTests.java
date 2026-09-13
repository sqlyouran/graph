package com.looptrip;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlanningSessionStoreTests {
    @TempDir Path temporaryDirectory;

    @Test
    void persistsAndRestoresVersionChainAndCurrentPointer() {
        PlanningSessionStore store = store(20);
        PlanningSession session = store.create(request());
        store.start(session, false);
        store.complete(session, response(), Map.of("budget", Map.of("before", 3000, "after", 3500)));
        int selected = session.currentVersion();

        PlanningSessionStore restored = store(20);
        PlanningSession loaded = restored.get(session.id());

        assertThat(loaded.state()).isEqualTo(PlanningSessionState.CLOSED);
        assertThat(loaded.versions()).hasSize(1);
        assertThat(loaded.currentVersion()).isEqualTo(selected);
        assertThat(loaded.versions().getFirst().requestDiff()).containsKey("budget");
        assertThat(loaded.versions().getFirst().rounds())
                .extracting(PlanningRoundSnapshot::round).containsExactly(1);
    }

    @Test
    void rejectsSessionsBeyondLiveLimitWithReasonAndSuggestion() {
        PlanningSessionStore store = store(1);
        store.create(request());

        assertThatThrownBy(() -> store.create(request()))
                .isInstanceOfSatisfying(SessionOperationException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(429);
                    assertThat(error.getMessage()).contains("达到上限");
                    assertThat(error.suggestion()).isNotBlank();
                });
    }

    @Test
    void repeatedCancellationIsIdempotent() {
        PlanningSessionStore store = store(20);
        PlanningSession session = store.create(request());
        store.start(session, false);

        store.cancel(session);
        store.cancel(session);

        assertThat(session.cancellationRequested()).isTrue();
    }

    @Test
    void restoresLegacyPerRoundRecordsAsOneVersion() {
        PlanningSessionStore store = store(20);
        PlanningSession session = store.create(request());
        TripPlan plan = TestTripPlans.complete(3);
        PlanningRoundSnapshot first = new PlanningRoundSnapshot(1, request(), plan, "test", 10,
                List.of("问题一"), List.of(), List.of(), List.of(), 100, "C1:a");
        PlanningRoundSnapshot second = new PlanningRoundSnapshot(2, request(), plan, "test", 12,
                List.of(), List.of(), List.of("问题一"), List.of(), 120, "");
        session.mutableVersions().add(new PlanningVersion(1, 1, Map.of(), request(), plan,
                first.problems(), PlanningTerminalState.SUCCESS, 1, 100, "test", 10, first, List.of()));
        session.mutableVersions().add(new PlanningVersion(2, 1, Map.of(), request(), plan,
                second.problems(), PlanningTerminalState.SUCCESS, 2, 120, "test", 12, second, List.of()));
        session.currentVersion(2);
        store.persist(session);

        PlanningSession restored = store(20).get(session.id());

        assertThat(restored.versions()).hasSize(1);
        assertThat(restored.currentVersion()).isEqualTo(1);
        assertThat(restored.versions().getFirst().rounds())
                .extracting(PlanningRoundSnapshot::round).containsExactly(1, 2);
    }

    @Test
    void awaitUserPersistsSnapshotAndRestoresWaitingUserAcrossRestart() {
        PlanningSessionStore store = store(20);
        PlanningSession session = store.create(request());
        store.start(session, false);
        GraphExecutionSnapshot snapshot =
                GraphExecutionSnapshot.at("awaitUser", GraphState.initial(request(), PlanningSeed.empty(), false));
        store.awaitUser(session, awaitingResponse(), snapshot);

        // 模拟进程重启：等待态 + 服务端快照必须原样带回来，才能从 awaitUser 断点恢复。
        PlanningSession restored = store(20).get(session.id());

        assertThat(restored.state()).isEqualTo(PlanningSessionState.WAITING_USER);
        assertThat(restored.terminalState()).isEqualTo(PlanningTerminalState.AWAITING_USER);
        assertThat(restored.snapshot()).isNotNull();
        assertThat(restored.snapshot().node()).isEqualTo("awaitUser");
        assertThat(restored.snapshot().compatible()).isTrue();
        // 等待态不落版本：方案通过机器验收但用户尚未接受，只有恢复走 END 才由 complete 收口。
        assertThat(restored.versions()).isEmpty();
    }

    @Test
    void legacyWaitingUserWithoutSnapshotDegradesToClosedOnRestore() {
        PlanningSessionStore store = store(20);
        PlanningSession session = store.create(request());
        store.start(session, false);
        // 模拟旧版本文件：停在等待态却没有快照，无从恢复。
        session.response(awaitingResponse());
        session.terminalState(PlanningTerminalState.AWAITING_USER);
        session.state(PlanningSessionState.WAITING_USER);
        store.persist(session);

        PlanningSession restored = store(20).get(session.id());

        // 无快照的等待态退化为已收尾，用户按首次请求重来（对应"旧文件无 snapshot 按首次请求处理"）。
        assertThat(restored.state()).isEqualTo(PlanningSessionState.CLOSED);
        assertThat(restored.terminalState()).isEqualTo(PlanningTerminalState.GUARDED);
        assertThat(restored.snapshot()).isNull();
    }

    private PlanningSessionStore store(int maxLive) {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        PlanningSessionStore store = new PlanningSessionStore(mapper,
                new SessionProperties(maxLive, Duration.ofMinutes(30), temporaryDirectory), Clock.systemUTC());
        store.restore();
        return store;
    }

    private PlanRequest request() {
        return new PlanRequest("上海", "杭州", LocalDate.of(2026, 10, 1), 3,
                3000, 700, "轻松", List.of("西湖"), 2);
    }

    private PlanResponse response() {
        TripPlan plan = TestTripPlans.complete(3);
        PlanningRoundSnapshot round = new PlanningRoundSnapshot(1, request(), plan, "test", 10,
                List.of("待修问题"), List.of(), List.of(), List.of(), 123, "C1:x");
        return new PlanResponse(plan, "test", 10, PlanStatus.MAX_ROUNDS, "待修", 1,
                List.of("待修问题"), List.of(round), PlanningTerminalState.GUARDED, null);
    }

    private PlanResponse awaitingResponse() {
        TripPlan plan = TestTripPlans.complete(3);
        PlanningRoundSnapshot round = new PlanningRoundSnapshot(1, request(), plan, "test", 10,
                List.of(), List.of(), List.of(), List.of(), 100, "");
        return new PlanResponse(plan, "test", 10, PlanStatus.AWAITING_USER,
                "方案已通过验收，等待用户决定", 1, List.of(), List.of(round),
                PlanningTerminalState.AWAITING_USER, null);
    }
}
