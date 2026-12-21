package com.blinkut.aiops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Map;

/**
 * Pure Java JSON-RPC 2.0 MCP Server over stdio.
 * Run with: java -jar ai-ops-service/target/ai-ops-service-1.0.0.jar --mcp
 */
public class McpStdioRunner {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final IncidentAnalyzer analyzer;

    public McpStdioRunner(IncidentAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    public void run() throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = br.readLine()) != null) {
            if (line.isBlank()) continue;
            Map<String, Object> req = MAPPER.readValue(line, new TypeReference<>() {});
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            if ("initialize".equals(method)) {
                send(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of(
                        "protocolVersion", "2024-11-05",
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "blinkut-ai-ops-mcp", "version", "1.0.0"))));
            } else if ("tools/list".equals(method)) {
                send(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("tools", List.of(
                        Map.of("name", "diagnose_incident", "description", "Diagnose error spikes from structured logs & RED metrics"),
                        Map.of("name", "trace_correlation_id", "description", "Reconstruct cross-service request trace"),
                        Map.of("name", "query_logs", "description", "Filter structured JSONL logs"),
                        Map.of("name", "get_red_metrics", "description", "Get latest RED metrics per service")
                ))));
            } else if ("tools/call".equals(method)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) req.getOrDefault("params", Map.of());
                String name = String.valueOf(params.get("name"));
                @SuppressWarnings("unchecked")
                Map<String, Object> args = (Map<String, Object>) params.getOrDefault("arguments", Map.of());
                Object result = switch (name) {
                    case "diagnose_incident" -> analyzer.analyze(String.valueOf(args.getOrDefault("question", "")));
                    case "trace_correlation_id" -> analyzer.trace(String.valueOf(args.getOrDefault("correlation_id", "")));
                    case "query_logs" -> analyzer.queryLogs(
                            args.get("service") == null ? null : String.valueOf(args.get("service")),
                            args.get("level") == null ? null : String.valueOf(args.get("level")),
                            args.get("time_contains") == null ? null : String.valueOf(args.get("time_contains")),
                            args.get("limit") instanceof Number n ? n.intValue() : 50);
                    case "get_red_metrics" -> analyzer.redMetrics();
                    default -> Map.of("error", "Unknown tool: " + name);
                };
                send(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of(
                        "content", List.of(Map.of("type", "text", "text", MAPPER.writeValueAsString(result))))));
            }
        }
    }

    private void send(Object obj) throws Exception {
        System.out.println(MAPPER.writeValueAsString(obj));
        System.out.flush();
    }
}
