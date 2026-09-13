package com.looptrip;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 运行时图导出：执行器跑哪张图，页面画哪张图——执行、测试、展示共用同一份图声明。 */
@RestController
public class GraphViewController {

    private final TravelPlanningEngine engine;

    public GraphViewController(TravelPlanningEngine engine) {
        this.engine = engine;
    }

    @GetMapping("/api/graph")
    public GraphDefinition.Export graph() {
        return engine.exportGraphView();
    }
}
