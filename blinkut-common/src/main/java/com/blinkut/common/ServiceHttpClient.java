package com.blinkut.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Lightweight HTTP/1.1 internal service client propagating X-Correlation-Id
 * and HMAC-signed X-Service-Token.
 */
@Component
public class ServiceHttpClient {
    private final HttpClient client;
    private final BlinkutConfig config;
    private final String serviceName;

    public ServiceHttpClient(BlinkutConfig config,
                             @Value("${spring.application.name:blinkut-service}") String serviceName) {
        this.config = config;
        this.serviceName = serviceName;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public HttpResponse<String> get(String url, String correlationId, long timeoutMs) throws Exception {
        HttpRequest req = base(url, correlationId, timeoutMs, null).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    public HttpResponse<String> postJson(String url, String rawJson, String correlationId, long timeoutMs, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder b = base(url, correlationId, timeoutMs, extraHeaders)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(rawJson == null ? "" : rawJson));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder base(String url, String correlationId, long timeoutMs, Map<String, String> extraHeaders) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("X-Service-Token", AuthUtil.signServiceToken(serviceName, config.serviceAuthSecret))
                .header("X-Service-Name", serviceName);
        if (correlationId != null && !correlationId.isBlank()) {
            b.header("X-Correlation-Id", correlationId);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(b::header);
        }
        return b;
    }
}
