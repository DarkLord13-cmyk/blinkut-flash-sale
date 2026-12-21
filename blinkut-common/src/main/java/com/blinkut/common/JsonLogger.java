package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class JsonLogger {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String serviceName;
    private final Path logFile;
    private final boolean silent;

    public JsonLogger(@Value("${spring.application.name:blinkut-service}") String serviceName,
                      BlinkutConfig config) {
        this.serviceName = serviceName;
        this.logFile = Path.of(config.logDir, "system.jsonl");
        this.silent = "true".equalsIgnoreCase(System.getenv("LOG_SILENT"));
        try {
            Files.createDirectories(this.logFile.getParent());
        } catch (Exception ignored) {}
    }

    public void info(String msg, Map<String, Object> fields) { log("info", msg, fields); }
    public void warn(String msg, Map<String, Object> fields) { log("warn", msg, fields); }
    public void error(String msg, Map<String, Object> fields) { log("error", msg, fields); }

    public synchronized void log(String level, String msg, Map<String, Object> fields) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", Instant.now().toString());
        entry.put("level", level);
        entry.put("service", serviceName);
        entry.put("msg", msg);
        if (fields != null) entry.putAll(fields);
        try {
            String line = MAPPER.writeValueAsString(entry);
            if ("error".equals(level)) {
                System.err.println(line);
            } else if (!silent) {
                System.out.println(line);
            }
            Files.writeString(logFile, line + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }
}
