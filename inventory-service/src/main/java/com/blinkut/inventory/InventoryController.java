package com.blinkut.inventory;

import com.blinkut.common.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@RestController
public class InventoryController {
    private final InventoryCoreService core;
    private final OutboxRepository outbox;
    private final BlinkutConfig config;
    private final JsonLogger logger;
    private final AtomicLong artificialLatencyMs = new AtomicLong(0);

    public InventoryController(InventoryCoreService core, OutboxRepository outbox,
                               BlinkutConfig config, JsonLogger logger) {
        this.core = core;
        this.outbox = outbox;
        this.config = config;
        this.logger = logger;
    }

    private void requireServiceAuth(HttpServletRequest req) {
        if (!config.enforceServiceAuth) return;
        String tok = req.getHeader("X-Service-Token");
        AuthUtil.VerifyResult v = AuthUtil.verifyServiceToken(tok, config.serviceAuthSecret, 300);
        if (!v.valid()) throw new ApiException(HttpStatus.FORBIDDEN, "Service auth failed: " + v.error(), "INVALID_SERVICE_TOKEN");
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "service", "inventory-service", "outbox", outbox.stats(),
                "artificial_latency_ms", artificialLatencyMs.get());
    }

    @PostMapping("/internal/seed")
    public Map<String, Object> seed(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        requireServiceAuth(req);
        String storeId = String.valueOf(body.getOrDefault("store_id", ""));
        String productId = String.valueOf(body.getOrDefault("product_id", ""));
        int stock = ((Number) body.getOrDefault("stock", -1)).intValue();
        if (storeId.isBlank() || productId.isBlank() || stock < 0) {
            throw new ApiException(400, "store_id, product_id, and non-negative integer stock are required", "BAD_REQUEST");
        }
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        int price = body.get("price_paise") instanceof Number n ? n.intValue() : 99900;
        Map<String, Object> inv = core.seedProduct(storeId, productId, stock, name, price, cid);
        core.flushOutbox();
        logger.info("inventory_seeded", Map.of("correlation_id", cid, "store_id", storeId, "product_id", productId, "stock", stock));
        return Map.of("ok", true, "inventory", inv);
    }

    @PostMapping("/internal/reserve")
    public ResponseEntity<Map<String, Object>> reserve(@RequestBody Map<String, Object> body, HttpServletRequest req) throws InterruptedException {
        requireServiceAuth(req);
        long delay = artificialLatencyMs.get();
        if (delay > 0) Thread.sleep(delay);

        String storeId = String.valueOf(body.getOrDefault("store_id", ""));
        String productId = String.valueOf(body.getOrDefault("product_id", ""));
        String userId = String.valueOf(body.getOrDefault("user_id", "anon"));
        int qty = body.get("qty") instanceof Number n ? n.intValue() : 1;
        int ttl = body.get("ttl_seconds") instanceof Number n && n.intValue() > 0
                ? n.intValue() : config.reservationTtlSeconds;
        if (storeId.isBlank() || productId.isBlank() || qty <= 0) {
            throw new ApiException(400, "store_id, product_id, and positive integer qty are required", "BAD_REQUEST");
        }
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        Map<String, Object> res = core.reserve(storeId, productId, userId, qty, ttl, cid);
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return ResponseEntity.status(409).body(Map.of(
                    "error", "Sold out / insufficient stock",
                    "code", res.get("reason"),
                    "available", res.get("available"),
                    "correlation_id", cid
            ));
        }
        return ResponseEntity.status(201).body(res);
    }

    @PostMapping("/internal/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        requireServiceAuth(req);
        String resId = String.valueOf(body.getOrDefault("reservation_id", ""));
        if (resId.isBlank()) throw new ApiException(400, "reservation_id is required", "BAD_REQUEST");
        Map<String, Object> res = core.confirm(resId, String.valueOf(req.getAttribute("correlation_id")));
        return ResponseEntity.status(Boolean.TRUE.equals(res.get("ok")) ? 200 : 409).body(res);
    }

    @PostMapping("/internal/release")
    public ResponseEntity<Map<String, Object>> release(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        requireServiceAuth(req);
        String resId = String.valueOf(body.getOrDefault("reservation_id", ""));
        String reason = String.valueOf(body.getOrDefault("reason", "COMPENSATION"));
        if (resId.isBlank()) throw new ApiException(400, "reservation_id is required", "BAD_REQUEST");
        Map<String, Object> res = core.release(resId, reason, String.valueOf(req.getAttribute("correlation_id")));
        return ResponseEntity.status(Boolean.TRUE.equals(res.get("ok")) ? 200 : 409).body(res);
    }

    @GetMapping("/internal/reservations/{id}")
    public ResponseEntity<?> getReservation(@PathVariable String id, HttpServletRequest req) {
        requireServiceAuth(req);
        Map<String, Object> r = core.getReservation(id);
        return r == null ? ResponseEntity.status(404).body(Map.of("error", "Reservation not found")) : ResponseEntity.ok(r);
    }

    @GetMapping("/internal/inventory/{storeId}/{productId}")
    public ResponseEntity<?> getItem(@PathVariable String storeId, @PathVariable String productId) {
        Map<String, Object> item = core.getInventoryItem(storeId, productId);
        return item == null ? ResponseEntity.status(404).body(Map.of("error", "Item not found")) : ResponseEntity.ok(item);
    }

    @GetMapping("/internal/audit")
    public Map<String, Object> audit() {
        return core.audit();
    }

    @PostMapping("/internal/outbox/flush")
    public Map<String, Object> flush() {
        core.flushOutbox();
        return Map.of("ok", true, "outbox", outbox.stats());
    }

    @PostMapping("/internal/fault/latency")
    public Map<String, Object> setLatency(@RequestBody Map<String, Object> body) {
        long ms = body.get("latency_ms") instanceof Number n ? Math.max(0, n.longValue()) : 0;
        artificialLatencyMs.set(ms);
        logger.warn("fault_latency_updated", Map.of("latency_ms", ms));
        return Map.of("ok", true, "artificial_latency_ms", ms);
    }
}
