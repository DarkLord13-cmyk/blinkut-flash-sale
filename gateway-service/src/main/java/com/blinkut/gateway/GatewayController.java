package com.blinkut.gateway;

import com.blinkut.common.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
public class GatewayController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ServiceHttpClient http;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    // Token-bucket rate limiter
    private volatile double rlRps;
    private volatile double rlBurst;
    private double rlTokens;
    private long rlLastMs = System.currentTimeMillis();

    // Backpressure gate
    private final AtomicInteger maxInflight;
    private final AtomicInteger inflight = new AtomicInteger(0);

    // Circuit breaker for Inventory (single-probe HALF_OPEN)
    private volatile String breakerState = "CLOSED";
    private final AtomicInteger breakerFailures = new AtomicInteger(0);
    private final AtomicBoolean halfOpenProbeInFlight = new AtomicBoolean(false);
    private volatile long breakerOpenedAt = 0;

    // Virtual waiting room (bounded with TTL eviction to prevent memory growth)
    private static final long WR_TICKET_TTL_MS = 10L * 60L * 1000L;
    private static final int WR_MAX_TRACKED = 10_000;
    private final AtomicBoolean waitingRoomEnabled;
    private volatile int wrAdmitPerSec;
    private final ConcurrentLinkedQueue<String> wrQueue = new ConcurrentLinkedQueue<>();
    private final Set<String> wrAdmitted = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Map<String, Object>> wrMeta = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> wrCreatedAtMs = new ConcurrentHashMap<>();

    public GatewayController(ServiceHttpClient http, BlinkutConfig config, RedMetrics metrics, JsonLogger logger) {
        this.http = http;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
        this.rlRps = config.rateLimitRps;
        this.rlBurst = config.rateLimitBurst;
        this.rlTokens = config.rateLimitBurst;
        this.maxInflight = new AtomicInteger(config.maxInflightReserves);
        this.waitingRoomEnabled = new AtomicBoolean(config.waitingRoomEnabled);
        this.wrAdmitPerSec = config.waitingRoomAdmitPerSec;
    }

    @Scheduled(fixedDelay = 200)
    public void admitWaitingRoom() {
        long nowMs = System.currentTimeMillis();
        int batch = Math.max(1, (int) Math.ceil(wrAdmitPerSec / 5.0));
        for (int i = 0; i < batch; i++) {
            String tok = wrQueue.poll();
            if (tok == null) break;
            wrAdmitted.add(tok);
            Map<String, Object> m = wrMeta.get(tok);
            if (m != null) m.put("admitted_at", TimeUtil.nowIso());
        }
        // Evict expired waiting-room tickets so maps stay bounded under sustained flash spikes
        if (wrCreatedAtMs.size() > 0 && (wrCreatedAtMs.size() > WR_MAX_TRACKED || (nowMs % 5000) < 250)) {
            long cutoff = nowMs - WR_TICKET_TTL_MS;
            wrCreatedAtMs.entrySet().removeIf(e -> {
                if (e.getValue() < cutoff) {
                    wrMeta.remove(e.getKey());
                    wrAdmitted.remove(e.getKey());
                    return true;
                }
                return false;
            });
        }
        metrics.setGauge("gateway_inflight_reserves", inflight.get(), Map.of());
        metrics.setGauge("gateway_waiting_room_depth", wrQueue.size(), Map.of());
        metrics.setGauge("gateway_inventory_breaker_open", "OPEN".equals(breakerState) ? 1 : 0, Map.of());
    }

    private synchronized int takeToken() {
        long now = System.currentTimeMillis();
        double elapsedSec = (now - rlLastMs) / 1000.0;
        rlTokens = Math.min(rlBurst, rlTokens + elapsedSec * rlRps);
        rlLastMs = now;
        if (rlTokens >= 1.0) {
            rlTokens -= 1.0;
            return 0;
        }
        return Math.max(1, (int) Math.ceil((1.0 - rlTokens) / Math.max(1.0, rlRps)));
    }

    private synchronized boolean breakerCanPass() {
        if ("CLOSED".equals(breakerState)) return true;
        if ("OPEN".equals(breakerState)) {
            if (System.currentTimeMillis() - breakerOpenedAt >= config.circuitBreakerResetMs) {
                breakerState = "HALF_OPEN";
                halfOpenProbeInFlight.set(true);
                return true;
            }
            return false;
        }
        // HALF_OPEN: allow strictly one probe request at a time
        return halfOpenProbeInFlight.compareAndSet(false, true);
    }

    private synchronized void breakerOk() {
        breakerFailures.set(0);
        halfOpenProbeInFlight.set(false);
        breakerState = "CLOSED";
    }

    private synchronized void breakerFail() {
        halfOpenProbeInFlight.set(false);
        if ("HALF_OPEN".equals(breakerState) || breakerFailures.incrementAndGet() >= config.circuitBreakerThreshold) {
            breakerState = "OPEN";
            breakerOpenedAt = System.currentTimeMillis();
        }
    }

    private String authClient(HttpServletRequest req, boolean optional) {
        String h = req.getHeader("Authorization");
        if (h == null || h.isBlank()) {
            if (optional || !config.requireClientAuth) return "anon";
            throw new ApiException(401, "Missing Authorization Bearer token", "UNAUTHORIZED");
        }
        if (!h.toLowerCase().startsWith("bearer ")) {
            throw new ApiException(401, "Invalid Authorization header format", "UNAUTHORIZED");
        }
        AuthUtil.VerifyResult vr = AuthUtil.verifyJwt(h.substring(7).trim(), config.jwtSecret);
        if (!vr.valid()) throw new ApiException(401, "Invalid token: " + vr.error(), "UNAUTHORIZED");
        return vr.subject();
    }

    private String joinWaitingRoom(String userId, String productId) {
        String tok = "wr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        wrQueue.add(tok);
        wrCreatedAtMs.put(tok, System.currentTimeMillis());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("token", tok);
        m.put("user_id", userId);
        m.put("product_id", productId);
        m.put("joined_at", TimeUtil.nowIso());
        wrMeta.put(tok, m);
        return tok;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "service", "api-gateway", "runtime", "Java 21 / Spring Boot 3.4.3",
                "eval_hooks_enabled", config.enableEvalHooks, "breaker_state", breakerState,
                "waiting_room_enabled", waitingRoomEnabled.get(), "waiting_room_depth", wrQueue.size(),
                "inflight_reserves", inflight.get());
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        return Map.of("service", "Blinkut Flash Sale API Gateway (Spring Boot 3)", "version", "1.0.0",
                "dashboard", "/dashboard", "openapi", "/openapi.yaml", "metrics", "/metrics");
    }

    @GetMapping(value = "/dashboard", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> dashboard() throws Exception {
        Path p = Path.of("observability/dashboard.html");
        if (!Files.exists(p)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(Files.readString(p));
    }

    @GetMapping(value = "/openapi.yaml", produces = "application/yaml")
    public ResponseEntity<String> openapi() throws Exception {
        Path p = Path.of("docs/openapi.yaml");
        if (!Files.exists(p)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/yaml")).body(Files.readString(p));
    }

    @PostMapping("/api/auth/token")
    public Map<String, Object> issueToken(@RequestBody(required = false) Map<String, Object> body) {
        String userId = body != null && body.get("user_id") != null
                ? String.valueOf(body.get("user_id"))
                : "usr_" + UUID.randomUUID().toString().substring(0, 8);
        return Map.of("id", userId, "token", AuthUtil.signJwt(userId, config.jwtSecret, 86400), "token_type", "Bearer");
    }

    // --- EXACT EVAL SETUP HOOK ---
    @PostMapping("/api/eval/setup")
    public ResponseEntity<?> evalSetup(@RequestBody Map<String, Object> body, HttpServletRequest req) throws Exception {
        if (!config.enableEvalHooks) throw new ApiException(404, "Eval hooks disabled", "EVAL_DISABLED");
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        String storeId = String.valueOf(body.getOrDefault("store_id", ""));
        String productId = String.valueOf(body.getOrDefault("product_id", ""));
        int stock = body.get("stock") instanceof Number n ? n.intValue() : -1;
        int userCount = body.get("users") instanceof Number n ? Math.max(0, Math.min(2000, n.intValue())) : 5;
        if (storeId.isBlank() || productId.isBlank() || stock < 0) {
            throw new ApiException(400, "Expected { store_id, product_id, stock, users }", "BAD_REQUEST");
        }
        HttpResponse<String> r = http.postJson(config.inventoryUrl + "/internal/seed",
                MAPPER.writeValueAsString(Map.of("store_id", storeId, "product_id", productId, "stock", stock)),
                cid, 5000, Map.of());
        if (r.statusCode() >= 400) return ResponseEntity.status(r.statusCode()).body(r.body());

        Thread.sleep(200);
        List<Map<String, String>> users = new ArrayList<>();
        for (int i = 1; i <= userCount; i++) {
            String id = "eval_user_" + i;
            users.add(Map.of("id", id, "token", AuthUtil.signJwt(id, config.jwtSecret, 86400)));
        }
        return ResponseEntity.ok(Map.of("store_id", storeId, "product_id", productId, "stock", stock, "users", users));
    }

    @GetMapping("/api/stores/nearest")
    public ResponseEntity<String> nearest(HttpServletRequest req) throws Exception {
        String qs = req.getQueryString() == null ? "" : "?" + req.getQueryString();
        HttpResponse<String> r = http.get(config.catalogUrl + "/internal/stores/nearest" + qs,
                String.valueOf(req.getAttribute("correlation_id")), 3000);
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @GetMapping("/api/stores/{storeId}/products")
    public ResponseEntity<String> storeProducts(@PathVariable String storeId, HttpServletRequest req) throws Exception {
        HttpResponse<String> r = http.get(config.catalogUrl + "/internal/stores/" +
                        URLEncoder.encode(storeId, StandardCharsets.UTF_8) + "/products",
                String.valueOf(req.getAttribute("correlation_id")), 2500);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON);
        r.headers().firstValue("X-Cache").ifPresent(v -> b.header("X-Cache", v));
        return b.body(r.body());
    }

    @PostMapping("/api/waiting-room/join")
    public ResponseEntity<Map<String, Object>> wrJoin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        String uid = authClient(req, true);
        String tok = joinWaitingRoom(uid, body != null && body.get("product_id") != null ? String.valueOf(body.get("product_id")) : "flash");
        int pos = Math.max(1, wrQueue.size());
        return ResponseEntity.status(202).body(Map.of("token", tok, "status", "WAITING", "position", pos,
                "estimated_wait_seconds", Math.max(1, (int) Math.ceil((double) pos / Math.max(1, wrAdmitPerSec)))));
    }

    @GetMapping("/api/waiting-room/status/{token}")
    public ResponseEntity<?> wrStatus(@PathVariable String token) {
        if (!wrMeta.containsKey(token)) return ResponseEntity.status(404).body(Map.of("error", "Ticket not found"));
        Map<String, Object> out = new LinkedHashMap<>(wrMeta.get(token));
        boolean admitted = wrAdmitted.contains(token);
        out.put("status", admitted ? "ADMITTED" : "WAITING");
        out.put("position", admitted ? 0 : Math.max(1, wrQueue.size()));
        return ResponseEntity.ok(out);
    }

    // --- REQUIRED CONTRACT: RESERVE ---
    @PostMapping("/api/cart/reserve")
    public ResponseEntity<?> reserve(@RequestBody Map<String, Object> body,
                                     @RequestParam(defaultValue = "false") boolean fallback_nearest,
                                     HttpServletRequest req) throws Exception {
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        int retryAfter = takeToken();
        if (retryAfter > 0) {
            metrics.incCounter("gateway_shed_total", Map.of("reason", "rate_limit"), 1);
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(retryAfter))
                    .body(Map.of("error", "Too many requests — shedding load", "code", "RATE_LIMITED", "retry_after", retryAfter));
        }

        if (waitingRoomEnabled.get()) {
            String wrTok = req.getHeader("X-Waiting-Room-Token");
            if (wrTok == null || !wrAdmitted.contains(wrTok)) {
                String t = joinWaitingRoom("anon", String.valueOf(body.getOrDefault("product_id", "flash")));
                metrics.incCounter("gateway_shed_total", Map.of("reason", "waiting_room"), 1);
                return ResponseEntity.status(429).header("Retry-After", "1")
                        .body(Map.of("error", "Waiting room active", "code", "WAITING_ROOM",
                                "waiting_room", Map.of("token", t, "status", "WAITING")));
            }
        }

        if (inflight.get() >= maxInflight.get()) {
            metrics.incCounter("gateway_shed_total", Map.of("reason", "backpressure"), 1);
            return ResponseEntity.status(429).header("Retry-After", "1")
                    .body(Map.of("error", "Server busy — backpressure engaged", "code", "BACKPRESSURE"));
        }

        String userId = authClient(req, false);
        if (!breakerCanPass()) {
            metrics.incCounter("gateway_shed_total", Map.of("reason", "circuit_open"), 1);
            return ResponseEntity.status(429).header("Retry-After", "2")
                    .body(Map.of("error", "Inventory degraded — circuit breaker open", "code", "CIRCUIT_OPEN"));
        }

        String storeId = String.valueOf(body.getOrDefault("store_id", ""));
        String productId = String.valueOf(body.getOrDefault("product_id", ""));
        int qty = body.get("qty") instanceof Number n ? n.intValue() : 1;
        if (storeId.isBlank() || productId.isBlank()) throw new ApiException(400, "store_id and product_id are required", "BAD_REQUEST");

        inflight.incrementAndGet();
        try {
            HttpResponse<String> resp = http.postJson(config.inventoryUrl + "/internal/reserve",
                    MAPPER.writeValueAsString(Map.of("store_id", storeId, "product_id", productId, "qty", qty, "user_id", userId)),
                    cid, config.circuitBreakerTimeoutMs, Map.of());
            if (resp.statusCode() >= 500) breakerFail(); else breakerOk();

            boolean doFallback = fallback_nearest || Boolean.TRUE.equals(body.get("fallback_nearest"));
            if (resp.statusCode() == 409 && doFallback) {
                double lat = body.get("lat") instanceof Number n ? n.doubleValue() : 12.9716;
                double lng = body.get("lng") instanceof Number n ? n.doubleValue() : 77.5946;
                String nUrl = config.catalogUrl + "/internal/stores/nearest?product_id="
                        + URLEncoder.encode(productId, StandardCharsets.UTF_8)
                        + "&lat=" + lat + "&lng=" + lng + "&qty=" + qty
                        + "&exclude_store_id=" + URLEncoder.encode(storeId, StandardCharsets.UTF_8);
                HttpResponse<String> nr = http.get(nUrl, cid, 2000);
                Map<String, Object> nData = MAPPER.readValue(nr.body(), new TypeReference<>() {});
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> candidates = (List<Map<String, Object>>) nData.getOrDefault("candidates", List.of());
                for (Map<String, Object> c : candidates) {
                    String altStore = String.valueOf(c.get("store_id"));
                    HttpResponse<String> ar = http.postJson(config.inventoryUrl + "/internal/reserve",
                            MAPPER.writeValueAsString(Map.of("store_id", altStore, "product_id", productId, "qty", qty, "user_id", userId)),
                            cid, config.circuitBreakerTimeoutMs, Map.of());
                    if (ar.statusCode() < 300) {
                        Map<String, Object> altBody = MAPPER.readValue(ar.body(), new TypeReference<>() {});
                        altBody.put("requested_store_id", storeId);
                        altBody.put("fulfilled_store_id", altStore);
                        altBody.put("fallback_nearest", true);
                        altBody.put("distance_km", c.get("distance_km"));
                        return ResponseEntity.status(201).body(altBody);
                    }
                }
            }
            return ResponseEntity.status(resp.statusCode()).contentType(MediaType.APPLICATION_JSON).body(resp.body());
        } catch (Exception e) {
            breakerFail();
            metrics.incCounter("gateway_inventory_timeouts_total", Map.of(), 1);
            logger.error("inventory_call_failed", Map.of("correlation_id", cid, "error", e.getMessage()));
            return ResponseEntity.status(429).header("Retry-After", "2")
                    .body(Map.of("error", "Inventory slow or unavailable", "code", "INVENTORY_TIMEOUT"));
        } finally {
            inflight.decrementAndGet();
        }
    }

    // --- REQUIRED CONTRACT: CHECKOUT ---
    @PostMapping("/api/checkout")
    public ResponseEntity<String> checkout(@RequestBody Map<String, Object> body, HttpServletRequest req) throws Exception {
        String userId = authClient(req, false);
        String idemKey = req.getHeader("Idempotency-Key");
        if (idemKey == null || idemKey.isBlank()) {
            throw new ApiException(400, "Idempotency-Key header is required", "MISSING_IDEMPOTENCY_KEY");
        }
        Map<String, Object> fwd = new LinkedHashMap<>(body);
        fwd.put("user_id", userId);
        HttpResponse<String> r = http.postJson(config.checkoutUrl + "/internal/checkout",
                MAPPER.writeValueAsString(fwd), String.valueOf(req.getAttribute("correlation_id")), 5000,
                Map.of("Idempotency-Key", idemKey));
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON);
        r.headers().firstValue("X-Idempotent-Replay").ifPresent(v -> b.header("X-Idempotent-Replay", v));
        return b.body(r.body());
    }

    // --- REQUIRED CONTRACT: PAYMENT WEBHOOK (forwards EXACT rawBody!) ---
    @PostMapping("/api/payments/webhook")
    public ResponseEntity<String> webhook(@RequestBody String rawBody, HttpServletRequest req) throws Exception {
        Map<String, String> headers = new HashMap<>();
        String sig = req.getHeader("X-Signature");
        if (sig != null) headers.put("X-Signature", sig);
        HttpResponse<String> r = http.postJson(config.checkoutUrl + "/internal/payments/webhook",
                rawBody, String.valueOf(req.getAttribute("correlation_id")), 5000, headers);
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @GetMapping("/api/orders/{id}")
    public ResponseEntity<String> getOrder(@PathVariable String id, HttpServletRequest req) throws Exception {
        authClient(req, false);
        HttpResponse<String> r = http.get(config.checkoutUrl + "/internal/orders/" +
                URLEncoder.encode(id, StandardCharsets.UTF_8), String.valueOf(req.getAttribute("correlation_id")), 3000);
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    // --- ADMIN, DLQ, REPLAY, AI OPS & DASHBOARD OVERVIEW ---
    @GetMapping("/api/admin/audit")
    public ResponseEntity<String> audit(HttpServletRequest req) throws Exception {
        return proxyGet(config.inventoryUrl + "/internal/audit", req);
    }

    @GetMapping("/api/admin/dlq")
    public ResponseEntity<String> dlq(HttpServletRequest req) throws Exception {
        String qs = req.getQueryString() == null ? "" : "?" + req.getQueryString();
        return proxyGet(config.notificationUrl + "/internal/dlq" + qs, req);
    }

    @PostMapping("/api/admin/dlq/replay")
    public ResponseEntity<String> dlqReplay(@RequestBody(required = false) String raw, HttpServletRequest req) throws Exception {
        HttpResponse<String> r = http.postJson(config.notificationUrl + "/internal/dlq/replay",
                raw == null ? "{}" : raw, String.valueOf(req.getAttribute("correlation_id")), 5000, Map.of());
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @PostMapping("/api/admin/catalog/replay")
    public ResponseEntity<String> catalogReplay(HttpServletRequest req) throws Exception {
        HttpResponse<String> r = http.postJson(config.catalogUrl + "/internal/replay", "{}",
                String.valueOf(req.getAttribute("correlation_id")), 10000, Map.of());
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @GetMapping("/api/admin/restock-suggestions")
    public ResponseEntity<String> restock(HttpServletRequest req) throws Exception {
        String qs = req.getQueryString() == null ? "" : "?" + req.getQueryString();
        return proxyGet(config.catalogUrl + "/internal/restock-suggestions" + qs, req);
    }

    @GetMapping("/api/admin/stream-stats")
    public ResponseEntity<String> streamStats(HttpServletRequest req) throws Exception {
        return proxyGet(config.catalogUrl + "/internal/stream-stats", req);
    }

    @GetMapping("/api/admin/notifications")
    public ResponseEntity<String> notifications(HttpServletRequest req) throws Exception {
        String qs = req.getQueryString() == null ? "" : "?" + req.getQueryString();
        return proxyGet(config.notificationUrl + "/internal/notifications" + qs, req);
    }

    @PostMapping("/api/admin/spike-config")
    public Map<String, Object> spikeConfig(@RequestBody Map<String, Object> body) {
        if (body.get("rate_limit_rps") instanceof Number n) rlRps = Math.max(1, n.doubleValue());
        if (body.get("rate_limit_burst") instanceof Number n) {
            rlBurst = Math.max(1, n.doubleValue());
            rlTokens = Math.min(rlTokens, rlBurst);
        }
        if (body.get("max_inflight_reserves") instanceof Number n) maxInflight.set(Math.max(1, n.intValue()));
        if (body.get("waiting_room_enabled") instanceof Boolean b) waitingRoomEnabled.set(b);
        if (body.get("waiting_room_admit_per_sec") instanceof Number n) wrAdmitPerSec = Math.max(1, n.intValue());
        if (Boolean.TRUE.equals(body.get("reset_breaker"))) breakerOk();
        return Map.of("ok", true, "rate_limit_rps", rlRps, "rate_limit_burst", rlBurst,
                "max_inflight_reserves", maxInflight.get(), "waiting_room_enabled", waitingRoomEnabled.get(),
                "breaker_state", breakerState);
    }

    @PostMapping("/api/ai-ops/ask")
    public ResponseEntity<String> aiOps(@RequestBody String raw, HttpServletRequest req) throws Exception {
        HttpResponse<String> r = http.postJson(config.aiOpsUrl + "/internal/ask",
                raw, String.valueOf(req.getAttribute("correlation_id")), 5000, Map.of());
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @GetMapping("/api/admin/overview")
    public Map<String, Object> overview(HttpServletRequest req) {
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ts", Instant.now().toString());
        Map<String, Object> services = new LinkedHashMap<>();
        services.put("gateway", Map.of("status", "ok", "breaker", breakerState,
                "waiting_room_depth", wrQueue.size(), "inflight_reserves", inflight.get()));
        services.put("catalog", safeGetMap(config.catalogUrl + "/health", cid));
        services.put("inventory", safeGetMap(config.inventoryUrl + "/health", cid));
        services.put("checkout", safeGetMap(config.checkoutUrl + "/health", cid));
        services.put("notification", safeGetMap(config.notificationUrl + "/health", cid));
        out.put("services", services);
        out.put("gateway_metrics", metrics.snapshot());
        Map<String, Object> audit = safeGetMap(config.inventoryUrl + "/internal/audit", cid);
        List<?> items = audit.get("items") instanceof List<?> l ? l : List.of();
        out.put("audit", Map.of("oversell_count", audit.getOrDefault("oversell_count", -1), "sku_count", items.size()));
        out.put("stream", safeGetMap(config.catalogUrl + "/internal/stream-stats", cid));
        Map<String, Object> restock = safeGetMap(config.catalogUrl + "/internal/restock-suggestions", cid);
        List<?> sugg = restock.get("suggestions") instanceof List<?> l ? l : List.of();
        out.put("top_restock", sugg.size() > 6 ? sugg.subList(0, 6) : sugg);
        return out;
    }

    private ResponseEntity<String> proxyGet(String url, HttpServletRequest req) throws Exception {
        HttpResponse<String> r = http.get(url, String.valueOf(req.getAttribute("correlation_id")), 3000);
        return ResponseEntity.status(r.statusCode()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    private Map<String, Object> safeGetMap(String url, String cid) {
        try {
            HttpResponse<String> r = http.get(url, cid, 1200);
            if (r.statusCode() >= 400) return Map.of("error", r.statusCode());
            return MAPPER.readValue(r.body(), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of("error", e.getMessage());
        }
    }
}
