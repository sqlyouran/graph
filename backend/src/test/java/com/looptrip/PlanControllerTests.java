package com.looptrip;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class PlanControllerTests {

    private static final String VALID_REQUEST = """
            {"origin":"上海","destination":"杭州","startDate":"2026-10-01","days":3,
             "budget":3000,"maxHotelPrice":700,"preferences":"轻松","maxRounds":2}
            """;

    @Mock private TravelPlanningEngine planningEngine;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new PlanController(planningEngine))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returnsLoopResultForValidRequest() throws Exception {
        when(planningEngine.plan(any())).thenReturn(new PlanResponse(
                TestTripPlans.complete(3), "qwen-test", 321, PlanStatus.COMPLETED, "基础契约通过", 1,
                List.of(), List.of()));

        mockMvc.perform(post("/api/plan/ask").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.destination").value("杭州"))
                .andExpect(jsonPath("$.plan.dailyPlans.length()").value(3))
                .andExpect(jsonPath("$.plan.totalCost").doesNotExist())
                .andExpect(jsonPath("$.model").value("qwen-test"))
                .andExpect(jsonPath("$.elapsedMs").value(321))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.roundsUsed").value(1))
                .andExpect(jsonPath("$.events").doesNotExist())
                .andExpect(jsonPath("$.constraintResults").doesNotExist());
    }

    @Test
    void returnsBadRequestForInvalidParameters() throws Exception {
        when(planningEngine.plan(any())).thenThrow(new PlanValidationException("maxRounds must be between 1 and 5"));
        mockMvc.perform(post("/api/plan/ask").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));
    }

    @Test
    void returnsBadGatewayForModelFailure() throws Exception {
        when(planningEngine.plan(any())).thenThrow(new ModelCallException("模型调用失败，请稍后重试"));
        mockMvc.perform(post("/api/plan/ask").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.errorCode").value("MODEL_CALL_FAILED"));
    }

    @Test
    void returnsBadRequestForMalformedJson() throws Exception {
        mockMvc.perform(post("/api/plan/ask").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("request body is missing or malformed"));
    }

    // ---- awaitUser 断点恢复的权威判道：硬字段 diff 说了算，按钮只是快捷方式 ----

    @Test
    void resumeRejectsReviseWhenHardFieldsChangedEvenIfButtonSaysRevise() throws Exception {
        PlanningSession session = waitingSession();
        // 用户点的是"小修改"，但页面日期已改：服务端按硬字段 diff 权威判为需求变化并拒绝，会话仍停在等待点。
        mockMvcWithStore().perform(post("/api/plan/" + session.id() + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"revise\",\"instruction\":\"第二天轻松一点\","
                                + "\"origin\":\"上海\",\"destination\":\"杭州\",\"startDate\":\"2026-10-05\",\"days\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("RESTART_REQUIRED"))
                .andExpect(jsonPath("$.message", containsString("出发日期")));
        assertThat(session.state()).isEqualTo(PlanningSessionState.WAITING_USER);
        assertThat(session.snapshot()).isNotNull();
    }

    @Test
    void resumeRejectsRestartWhenHardFieldsUnchanged() throws Exception {
        PlanningSession session = waitingSession();
        // 硬字段没变却点"需求变了"：明确提示走小修改，而不是让用户无谓地新建行程。
        mockMvcWithStore().perform(post("/api/plan/" + session.id() + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"restart\",\"instruction\":\"\","
                                + "\"origin\":\"上海\",\"destination\":\"杭州\",\"startDate\":\"2026-10-01\",\"days\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("NO_REQUIREMENT_CHANGE"))
                .andExpect(jsonPath("$.suggestion", containsString("小修改")));
        assertThat(session.state()).isEqualTo(PlanningSessionState.WAITING_USER);
    }

    @Test
    void resumeAcceptsReviseWhenHardFieldsUnchanged() throws Exception {
        PlanningSession session = waitingSession();
        when(planningEngine.resume(any(), any())).thenReturn(new TravelPlanningEngine.GraphRunOutcome(
                new PlanResponse(TestTripPlans.complete(3), "qwen-test", 10, PlanStatus.COMPLETED,
                        "基础契约通过", 2, List.of(), List.of()), null));

        mockMvcWithStore().perform(post("/api/plan/" + session.id() + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"revise\",\"instruction\":\"第二天轻松一点\","
                                + "\"origin\":\"上海\",\"destination\":\"杭州\",\"startDate\":\"2026-10-01\",\"days\":3}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.decision").value("REVISE"));
        assertThat(session.state()).isEqualTo(PlanningSessionState.CLOSED);
    }

    @TempDir
    Path temporaryDirectory;
    private PlanningSessionStore resumeStore;

    /** 造一个停在等待点、带服务端快照的会话：与生产 awaitUser 落点一致（不落 versions）。 */
    private PlanningSession waitingSession() {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        resumeStore = new PlanningSessionStore(mapper,
                new SessionProperties(20, Duration.ofMinutes(30), temporaryDirectory), Clock.systemUTC());
        resumeStore.restore();
        PlanRequest request = new PlanRequest("上海", "杭州", LocalDate.of(2026, 10, 1), 3,
                3000, 700, "轻松", List.of("西湖"), 2);
        PlanningSession session = resumeStore.create(request);
        resumeStore.start(session, false);
        TripPlan plan = TestTripPlans.complete(3);
        PlanningRoundSnapshot round = new PlanningRoundSnapshot(1, request, plan, "test", 10,
                List.of(), List.of(), List.of(), List.of(), 100, "");
        resumeStore.awaitUser(session, new PlanResponse(plan, "test", 10, PlanStatus.AWAITING_USER,
                        "方案已通过验收，等待用户决定", 1, List.of(), List.of(round),
                        PlanningTerminalState.AWAITING_USER, null),
                GraphExecutionSnapshot.at("awaitUser", GraphState.initial(request, PlanningSeed.empty(), false)));
        return session;
    }

    private MockMvc mockMvcWithStore() {
        return MockMvcBuilders.standaloneSetup(new PlanController(planningEngine, resumeStore,
                        new SsePlanningEventSink(resumeStore), new PlanningSessionContext(), null,
                        Runnable::run, null, null, null))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }
}
