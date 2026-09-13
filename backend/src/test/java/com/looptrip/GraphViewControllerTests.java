package com.looptrip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 同源导出：/api/graph 交给页面的图，必须就是执行器正在跑的那份运行时图声明。 */
class GraphViewControllerTests {

    private final TravelPlanningEngine engine =
            new TravelPlanningEngine(null, null, null, new InMemoryPlanningEventSink());

    @Test
    void exportsTheSameRuntimeGraphExecutionUses() {
        GraphDefinition.Export export = engine.exportGraphView();
        assertEquals("START", export.start());
        assertEquals(8, export.nodes().size());
        assertTrue(export.nodes().containsAll(List.of(
                "preflight", "flights", "hotels", "attractions", "weather", "generate", "validate", "awaitUser")));
        assertEquals(16, export.edges().size());
        assertEquals(Set.of("END", "GUARDED", "PREFLIGHT_FAILED"), Set.copyOf(export.terminals()));
        assertEquals(1, export.joins().size());
        assertEquals("generate", export.joins().getFirst().targetNode());
        assertEquals(Set.of("flights", "hotels", "attractions", "weather"), export.joins().getFirst().sourceNodes());
    }

    @Test
    void apiGraphServesRuntimeExportForPageView() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new GraphViewController(engine)).build();
        mockMvc.perform(get("/api/graph"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.start").value("START"))
                .andExpect(jsonPath("$.nodes.length()").value(8))
                .andExpect(jsonPath("$.edges.length()").value(16))
                .andExpect(jsonPath("$.joins[0].targetNode").value("generate"))
                .andExpect(jsonPath("$.joins[0].sourceNodes.length()").value(4));
    }
}
