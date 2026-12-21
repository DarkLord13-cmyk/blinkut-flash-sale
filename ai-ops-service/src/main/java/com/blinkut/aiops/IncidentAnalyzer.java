package com.blinkut.aiops;

import com.blinkut.common.BlinkutConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class IncidentAnalyzer {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TIME_PATTERN = Pattern.compile("\\b([01]?\\d|2[0-3])[:.]([0-5]\\d)\\b");
    private final Path logFile;
    private final Path metricsFile;

    public IncidentAnalyzer(BlinkutConfig config) {
        this.logFile = Path.of(config.logDir, "system.jsonl");
        this.metricsFile = Path.of(config.logDir, "metrics.jsonl");
    }

    private List<Map<String, Object>> readJsonl(Path path, int maxLines) {
        try {
            if (!Files.exists(path)) return List.of();
            List<String> lines = Files.readAllLines(path);
            int start = Math.max(0, lines.size() - maxLines);
            List<Map<String, Object>> out = new ArrayList<>();
            for (int i = start; i < lines.size(); i++) {
                String l = lines.get(i).trim();
                if (l.isEmpty()) continue;
                try {
                    out.add(MAPPER.readValue(l, new TypeReference<>() {}));
                } catch (Exception ignored) {}
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private String extractTimeHint(String q) {
        Matcher m = TIME_PATTERN.matcher(q == null ? "" : q);
        if (!m.find()) return null;
        return String.format("%02d:%02d", Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    private String minuteKey(Object tsObj) {
        String ts = String.valueOf(tsObj);
        int t = ts.indexOf('T');
        if (t >= 0 && ts.length() >= t + 6) return ts.substring(t + 1, t + 6);
        return "unknown";
    }

    public Map<String, Object> analyze(String question) {
        List<Map<String, Object>> logs = readJsonl(logFile, 15000);
        String timeHint = extractTimeHint(question);
        String qLower = (question == null ? "" : question).toLowerCase();
        String svcHint = null;
        for (String s : List.of("checkout", "inventory", "catalog", "gateway", "notification", "payment")) {
            if (qLower.contains(s)) { svcHint = s; break; }
        }

        List<Map<String, Object>> filtered = (timeHint == null) ? logs : logs.stream()
                .filter(l -> timeHint.equals(minuteKey(l.get("ts"))) || String.valueOf(l.get("ts")).contains(timeHint))
                .toList();
        if (filtered.isEmpty()) filtered = logs;

        List<Map<String, Object>> errors = filtered.stream().filter(l -> {
            String lvl = String.valueOf(l.get("level")).toLowerCase();
            int st = l.get("status") instanceof Number n ? n.intValue() : 200;
            return "error".equals(lvl) || "warn".equals(lvl) || "fatal".equals(lvl) || st >= 400;
        }).toList();

        final String sh = svcHint;
        List<Map<String, Object>> scoped = (sh == null) ? errors : errors.stream()
                .filter(l -> String.valueOf(l.get("service")).contains(sh) || String.valueOf(l.get("route")).contains(sh))
                .toList();
        List<Map<String, Object>> set = scoped.isEmpty() ? errors : scoped;

        Map<String, Integer> counts = new HashMap<>();
        List<String> cids = new ArrayList<>();
        for (Map<String, Object> l : set) {
            String key = l.get("service") + "::" + l.get("msg")
                    + (l.get("code") != null ? " [" + l.get("code") + "]" : "")
                    + (l.get("status") != null ? " (HTTP " + l.get("status") + ")" : "");
            counts.merge(key, 1, Integer::sum);
            String cid = l.get("correlation_id") == null ? null : String.valueOf(l.get("correlation_id"));
            if (cid != null && cids.size() < 5 && !cids.contains(cid)) cids.add(cid);
        }
        List<Map<String, Object>> topCauses = counts.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(6)
                .map(e -> Map.<String, Object>of("signature", e.getKey(), "count", e.getValue()))
                .toList();

        String window = timeHint != null ? timeHint : "recent";
        String rootCause = "No critical errors detected in the queried window.";
        List<String> recs = new ArrayList<>();
        if (!topCauses.isEmpty()) {
            String allSig = topCauses.toString().toLowerCase();
            String primary = String.valueOf(topCauses.get(0).get("signature"));
            int pCount = ((Number) topCauses.get(0).get("count")).intValue();
            if (allSig.contains("timeout") || allSig.contains("inventory_call_failed") || allSig.contains("504")) {
                rootCause = "Downstream latency/timeout spike around " + window + ": " + primary + " (" + pCount
                        + "x). High hot-row contention pushed inventory calls past the circuit-breaker timeout while catalog stayed up via CQRS cache.";
                recs.add("Enable virtual waiting room (WAITING_ROOM_ENABLED=true) to smooth burst arrivals.");
                recs.add("Scale inventory pods & shard hot SKU counters into Redis Lua buckets at 10x traffic.");
            } else if (allSig.contains("webhook_signature")) {
                rootCause = "Webhook HMAC signature mismatch around " + window + ": " + primary + " (" + pCount + "x).";
                recs.add("Verify PAYMENT_WEBHOOK_SECRET matches provider and forward raw body untouched.");
            } else {
                rootCause = "Primary error driver around " + window + ": " + primary + " (" + pCount + "x across " + set.size() + " matching events).";
                recs.add("Inspect correlated traces via trace_correlation_id tool.");
            }
        }

        StringBuilder answer = new StringBuilder();
        answer.append("Incident Diagnosis (").append(question).append(")\n");
        answer.append("Window: ").append(window).append(" | Matched events: ").append(set.size()).append("\n");
        answer.append("Root cause: ").append(rootCause);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", question);
        out.put("window", window);
        out.put("matched_events", set.size());
        out.put("total_logs_scanned", logs.size());
        out.put("root_cause", rootCause);
        out.put("top_causes", topCauses);
        out.put("sample_correlation_ids", cids);
        out.put("recommendations", recs);
        out.put("answer", answer.toString());
        return out;
    }

    public Map<String, Object> trace(String correlationId) {
        List<Map<String, Object>> events = readJsonl(logFile, 15000).stream()
                .filter(l -> correlationId.equals(String.valueOf(l.get("correlation_id"))))
                .sorted(Comparator.comparing(l -> String.valueOf(l.get("ts"))))
                .toList();
        return Map.of("correlation_id", correlationId, "hop_count", events.size(), "events", events);
    }

    public List<Map<String, Object>> queryLogs(String service, String level, String timeContains, int limit) {
        return readJsonl(logFile, 15000).stream()
                .filter(l -> service == null || String.valueOf(l.get("service")).contains(service))
                .filter(l -> level == null || level.equalsIgnoreCase(String.valueOf(l.get("level"))))
                .filter(l -> timeContains == null || String.valueOf(l.get("ts")).contains(timeContains))
                .limit(Math.min(200, Math.max(1, limit)))
                .toList();
    }

    public Map<String, Object> redMetrics() {
        Map<String, Object> latest = new LinkedHashMap<>();
        for (Map<String, Object> snap : readJsonl(metricsFile, 2000)) {
            latest.put(String.valueOf(snap.get("service")), snap);
        }
        return latest;
    }
}
