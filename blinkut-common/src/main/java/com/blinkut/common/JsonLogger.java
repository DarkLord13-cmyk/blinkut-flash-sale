package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Non-blocking structured JSONL logger with bounded async writer queue and
 * size-based rotation (5 MB cap, 1 backup file) so HTTP request threads never
 * stall on disk I/O and ephemeral container disks never fill up.
 */
@Component
public class JsonLogger {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long MAX_FILE_BYTES = 5L * 1024L * 1024L;
    private static final int QUEUE_CAPACITY = 4096;

    private final String serviceName;
    private final Path logFile;
    private final Path backupFile;
    private final boolean silent;
    private final LinkedBlockingQueue<String> fileQueue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);

    public JsonLogger(@Value("${spring.application.name:blinkut-service}") String serviceName,
                      BlinkutConfig config) {
        this.serviceName = serviceName;
        this.logFile = Path.of(config.logDir, "system.jsonl");
        this.backupFile = Path.of(config.logDir, "system.jsonl.1");
        this.silent = "true".equalsIgnoreCase(System.getenv("LOG_SILENT"));
        try {
            Files.createDirectories(this.logFile.getParent());
        } catch (Exception ignored) {}

        Thread writer = new Thread(this::drainLoop, "blinkut-log-writer");
        writer.setDaemon(true);
        writer.start();
    }

    public void info(String msg, Map<String, Object> fields) { log("info", msg, fields); }
    public void warn(String msg, Map<String, Object> fields) { log("warn", msg, fields); }
    public void error(String msg, Map<String, Object> fields) { log("error", msg, fields); }

    public void log(String level, String msg, Map<String, Object> fields) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", TimeUtil.nowIso());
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
            // Non-blocking enqueue: drop under extreme saturation rather than stalling request threads
            fileQueue.offer(line + "\n");
        } catch (Exception ignored) {}
    }

    private void drainLoop() {
        while (true) {
            try {
                String line = fileQueue.take();
                rotateIfNeeded();
                Files.writeString(logFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ignored) {}
        }
    }

    private void rotateIfNeeded() {
        try {
            if (Files.exists(logFile) && Files.size(logFile) >= MAX_FILE_BYTES) {
                Files.move(logFile, backupFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {}
    }
}
