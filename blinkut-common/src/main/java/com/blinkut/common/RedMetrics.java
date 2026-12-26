package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight Prometheus RED metrics registry (Rate, Errors, Duration histogram).
 */
@Component
public class RedMetrics {
    private static final double[] BUCKETS = {0.002, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0};
    private static final long MAX_METRICS_FILE_BYTES = 2L * 1024L * 1024L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String serviceName;
    private final Path metricsFile;
    private final Path metricsBackupFile;
    private final long startMs = System.currentTimeMillis();

    private final ConcurrentHashMap<String, ConcurrentHashMap<String, LongAdder>> counters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Double>> gauges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, HistSeries>> histograms = new ConcurrentHashMap<>();

    public RedMetrics(@Value("${spring.application.name:blinkut-service}") String serviceName,
                      BlinkutConfig config) {
        this.serviceName = serviceName;
        this.metricsFile = Path.of(config.logDir, "metrics.jsonl");
        this.metricsBackupFile = Path.of(config.logDir, "metrics.jsonl.1");
        try {
            Files.createDirectories(this.metricsFile.getParent());
        } catch (Exception ignored) {}
    }

    private static String labelKey(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return "";
        List<String> keys = new ArrayList<>(labels.keySet());
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sb.append(',');
            String k = keys.get(i);
            String v = String.valueOf(labels.get(k)).replace("\"", "\\\"");
            sb.append(k).append("=\"").append(v).append("\"");
        }
        return sb.toString();
    }

    public void incCounter(String name, Map<String, String> labels, long delta) {
        counters.computeIfAbsent(name, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(labelKey(labels), k -> new LongAdder())
                .add(delta);
    }

    public void setGauge(String name, double value, Map<String, String> labels) {
        gauges.computeIfAbsent(name, k -> new ConcurrentHashMap<>())
                .put(labelKey(labels), value);
    }

    public void observeHistogram(String name, double seconds, Map<String, String> labels) {
        HistSeries s = histograms.computeIfAbsent(name, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(labelKey(labels), k -> new HistSeries(BUCKETS.length));
        s.observe(seconds, BUCKETS);
    }

    public void recordRequest(String method, String route, int status, double durationMs) {
        String statusClass = (status / 100) + "xx";
        Map<String, String> cLabels = new HashMap<>();
        cLabels.put("service", serviceName);
        cLabels.put("method", method);
        cLabels.put("route", route);
        cLabels.put("status", String.valueOf(status));
        cLabels.put("status_class", statusClass);
        incCounter("http_requests_total", cLabels, 1);

        if (status >= 500) {
            incCounter("http_errors_total", Map.of("service", serviceName, "method", method, "route", route, "status", String.valueOf(status)), 1);
        }
        observeHistogram("http_request_duration_seconds", durationMs / 1000.0,
                Map.of("service", serviceName, "method", method, "route", route));
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> cOut = new LinkedHashMap<>();
        counters.forEach((name, map) -> {
            Map<String, Long> vals = new LinkedHashMap<>();
            map.forEach((k, v) -> vals.put(k, v.sum()));
            cOut.put(name, vals);
        });
        Map<String, Object> gOut = new LinkedHashMap<>();
        gauges.forEach((name, map) -> gOut.put(name, new LinkedHashMap<>(map)));
        Map<String, Object> hOut = new LinkedHashMap<>();
        histograms.forEach((name, map) -> {
            Map<String, Object> series = new LinkedHashMap<>();
            map.forEach((k, s) -> series.put(k, s.toSummary(BUCKETS)));
            hOut.put(name, series);
        });
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("ts", TimeUtil.nowIso());
        snap.put("service", serviceName);
        snap.put("uptimeSec", (System.currentTimeMillis() - startMs) / 1000);
        snap.put("counters", cOut);
        snap.put("gauges", gOut);
        snap.put("histograms", hOut);
        return snap;
    }

    public String toPrometheus() {
        StringBuilder sb = new StringBuilder();
        counters.forEach((name, map) -> {
            sb.append("# TYPE ").append(name).append(" counter\n");
            map.forEach((k, v) -> sb.append(name).append(k.isEmpty() ? "" : "{" + k + "}").append(" ").append(v.sum()).append('\n'));
        });
        gauges.forEach((name, map) -> {
            sb.append("# TYPE ").append(name).append(" gauge\n");
            map.forEach((k, v) -> sb.append(name).append(k.isEmpty() ? "" : "{" + k + "}").append(" ").append(v).append('\n'));
        });
        histograms.forEach((name, map) -> {
            sb.append("# TYPE ").append(name).append(" histogram\n");
            map.forEach((k, s) -> {
                synchronized (s) {
                    for (int i = 0; i < BUCKETS.length; i++) {
                        String lbl = k.isEmpty() ? "le=\"" + BUCKETS[i] + "\"" : k + ",le=\"" + BUCKETS[i] + "\"";
                        sb.append(name).append("_bucket{").append(lbl).append("} ").append(s.counts[i]).append('\n');
                    }
                    String inf = k.isEmpty() ? "le=\"+Inf\"" : k + ",le=\"+Inf\"";
                    sb.append(name).append("_bucket{").append(inf).append("} ").append(s.count).append('\n');
                    sb.append(name).append("_sum").append(k.isEmpty() ? "" : "{" + k + "}").append(" ").append(String.format(Locale.ROOT, "%.6f", s.sum)).append('\n');
                    sb.append(name).append("_count").append(k.isEmpty() ? "" : "{" + k + "}").append(" ").append(s.count).append('\n');
                }
            });
        });
        return sb.toString();
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void persistSnapshot() {
        try {
            if (Files.exists(metricsFile) && Files.size(metricsFile) >= MAX_METRICS_FILE_BYTES) {
                Files.move(metricsFile, metricsBackupFile, StandardCopyOption.REPLACE_EXISTING);
            }
            String line = MAPPER.writeValueAsString(snapshot());
            Files.writeString(metricsFile, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    private static final class HistSeries {
        final long[] counts;
        double sum = 0;
        long count = 0;

        HistSeries(int n) { this.counts = new long[n]; }

        synchronized void observe(double v, double[] buckets) {
            sum += v;
            count++;
            for (int i = 0; i < buckets.length; i++) {
                if (v <= buckets[i]) counts[i]++;
            }
        }

        synchronized Map<String, Object> toSummary(double[] buckets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", count);
            m.put("sum", Math.round(sum * 1_000_000.0) / 1_000_000.0);
            m.put("avgMs", count > 0 ? Math.round((sum / count) * 100000.0) / 100.0 : 0.0);
            m.put("p95Ms", quantileMs(buckets, 0.95));
            m.put("p99Ms", quantileMs(buckets, 0.99));
            return m;
        }

        private double quantileMs(double[] buckets, double q) {
            if (count == 0) return 0.0;
            double target = count * q;
            for (int i = 0; i < buckets.length; i++) {
                if (counts[i] >= target) {
                    long prev = i == 0 ? 0 : counts[i - 1];
                    double prevBound = i == 0 ? 0 : buckets[i - 1];
                    double frac = Math.min(1.0, Math.max(0.0, (target - prev) / Math.max(1.0, counts[i] - prev)));
                    return Math.round((prevBound + (buckets[i] - prevBound) * frac) * 100000.0) / 100.0;
                }
            }
            return buckets[buckets.length - 1] * 1000.0;
        }
    }
}
