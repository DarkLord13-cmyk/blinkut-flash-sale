package com.blinkut.aiops;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class AiOpsController {
    private final IncidentAnalyzer analyzer;

    public AiOpsController(IncidentAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "service", "ai-ops-service", "mcp_command", "java -jar ai-ops-service.jar --mcp");
    }

    @PostMapping("/internal/ask")
    public Map<String, Object> ask(@RequestBody Map<String, Object> body) {
        String q = String.valueOf(body.getOrDefault("question", body.getOrDefault("q", "Summarize incidents")));
        return analyzer.analyze(q);
    }

    @GetMapping("/internal/traces/{correlationId}")
    public Map<String, Object> trace(@PathVariable String correlationId) {
        return analyzer.trace(correlationId);
    }

    @GetMapping("/internal/logs")
    public Map<String, Object> logs(@RequestParam(required = false) String service,
                                    @RequestParam(required = false) String level,
                                    @RequestParam(required = false) String time,
                                    @RequestParam(defaultValue = "50") int limit) {
        List<Map<String, Object>> list = analyzer.queryLogs(service, level, time, limit);
        return Map.of("count", list.size(), "logs", list);
    }

    @GetMapping("/internal/red-metrics")
    public Map<String, Object> metrics() {
        return analyzer.redMetrics();
    }
}
