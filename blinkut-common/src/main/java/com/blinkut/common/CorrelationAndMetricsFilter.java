package com.blinkut.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationAndMetricsFilter extends OncePerRequestFilter {
    private final String serviceName;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    public CorrelationAndMetricsFilter(@Value("${spring.application.name:blinkut-service}") String serviceName,
                                       RedMetrics metrics, JsonLogger logger) {
        this.serviceName = serviceName;
        this.metrics = metrics;
        this.logger = logger;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String cid = req.getHeader("X-Correlation-Id");
        if (cid == null || cid.isBlank()) cid = UUID.randomUUID().toString();
        req.setAttribute("correlation_id", cid);
        res.setHeader("X-Correlation-Id", cid);
        res.setHeader("X-Service", serviceName);

        // CORS for live dashboard
        res.setHeader("Access-Control-Allow-Origin", "*");
        res.setHeader("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS");
        res.setHeader("Access-Control-Allow-Headers",
                "Content-Type,Authorization,Idempotency-Key,X-Signature,X-Correlation-Id,X-Waiting-Room-Token,X-Service-Token");
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            res.setStatus(204);
            return;
        }

        long start = System.nanoTime();
        try {
            chain.doFilter(req, res);
        } finally {
            String path = req.getRequestURI();
            if (!"/metrics".equals(path) && !"/metrics/json".equals(path) && !"/health".equals(path)) {
                double durMs = (System.nanoTime() - start) / 1_000_000.0;
                int status = res.getStatus();
                metrics.recordRequest(req.getMethod(), normalizeRoute(path), status, durMs);
                if (!"false".equalsIgnoreCase(System.getenv("LOG_REQUESTS"))) {
                    Map<String, Object> fields = new LinkedHashMap<>();
                    fields.put("correlation_id", cid);
                    fields.put("method", req.getMethod());
                    fields.put("route", path);
                    fields.put("status", status);
                    fields.put("duration_ms", Math.round(durMs * 100.0) / 100.0);
                    if (status >= 500) logger.error("http_request", fields);
                    else if (status >= 400) logger.warn("http_request", fields);
                    else logger.info("http_request", fields);
                }
            }
        }
    }

    private String normalizeRoute(String path) {
        if (path.matches("^/api/stores/[^/]+/products$")) return "/api/stores/:storeId/products";
        if (path.matches("^/api/orders/[^/]+$")) return "/api/orders/:id";
        if (path.matches("^/internal/reservations/[^/]+$")) return "/internal/reservations/:id";
        if (path.matches("^/internal/orders/[^/]+$")) return "/internal/orders/:id";
        if (path.matches("^/internal/inventory/[^/]+/[^/]+$")) return "/internal/inventory/:storeId/:productId";
        return path;
    }
}
