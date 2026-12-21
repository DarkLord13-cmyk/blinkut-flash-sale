package com.blinkut.catalog;

import com.blinkut.common.EventBroker;
import com.blinkut.common.EventTypes;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
public class CatalogController {
    private final CatalogReadService catalog;
    private final EventBroker broker;

    public CatalogController(CatalogReadService catalog, EventBroker broker) {
        this.catalog = catalog;
        this.broker = broker;
    }

    @GetMapping("/health")
    public Map<String, Object> health() { return catalog.health(); }

    @GetMapping("/internal/stores/{storeId}/products")
    public ResponseEntity<Map<String, Object>> products(@PathVariable String storeId) {
        CatalogReadService.CacheResult r = catalog.getStoreProducts(storeId);
        return ResponseEntity.ok().header("X-Cache", r.hit() ? "HIT" : "MISS").body(r.data());
    }

    @GetMapping("/internal/stores/nearest")
    public Map<String, Object> nearest(@RequestParam String product_id,
                                       @RequestParam(defaultValue = "12.9716") double lat,
                                       @RequestParam(defaultValue = "77.5946") double lng,
                                       @RequestParam(defaultValue = "1") int qty,
                                       @RequestParam(required = false) String exclude_store_id) {
        return catalog.findNearestStores(product_id, lat, lng, Math.max(1, qty), exclude_store_id);
    }

    @GetMapping("/internal/restock-suggestions")
    public Map<String, Object> restock(@RequestParam(defaultValue = "15") int window_minutes,
                                       @RequestParam(defaultValue = "60") int target_cover_minutes) {
        return catalog.getRestockSuggestions(Math.max(1, window_minutes), Math.max(5, target_cover_minutes));
    }

    @PostMapping("/internal/replay")
    public Map<String, Object> replay(HttpServletRequest req) {
        return catalog.replayAll(String.valueOf(req.getAttribute("correlation_id")));
    }

    @GetMapping("/internal/stream-stats")
    public Map<String, Object> streamStats() {
        return broker.stats(EventTypes.STREAM_EVENTS);
    }
}
