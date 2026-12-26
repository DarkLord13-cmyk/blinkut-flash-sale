package com.blinkut.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;

@Configuration
public class DataSourceConfig {
    @Bean
    @ConditionalOnMissingBean(DataSource.class)
    public DataSource dataSource(BlinkutConfig config,
                                 @Value("${spring.application.name:blinkut-service}") String serviceName) throws Exception {
        int poolSize = resolvePoolSize(config.dbPoolSize, serviceName);
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("blinkut-pool-" + serviceName);
        hc.setMinimumIdle(Math.min(2, poolSize));
        hc.setConnectionTimeout(5000);
        if ("postgres".equalsIgnoreCase(config.storageMode)) {
            String raw = BlinkutConfig.env("DATABASE_URL", "jdbc:postgresql://127.0.0.1:5432/blinkut");
            String dbUser = BlinkutConfig.env("DB_USER", "");
            String dbPass = BlinkutConfig.env("DB_PASS", "");
            if (raw.startsWith("jdbc:")) {
                hc.setJdbcUrl(raw);
            } else {
                ParsedPg parsed = parsePostgresUrl(raw);
                hc.setJdbcUrl(parsed.jdbcUrl());
                if (dbUser.isBlank() && parsed.user() != null) dbUser = parsed.user();
                if (dbPass.isBlank() && parsed.password() != null) dbPass = parsed.password();
            }
            hc.setUsername(dbUser.isBlank() ? "blinkut" : dbUser);
            hc.setPassword(dbPass.isBlank() ? "blinkut_pass" : dbPass);
            hc.setDriverClassName("org.postgresql.Driver");
            hc.setMaximumPoolSize(poolSize);
        } else {
            Files.createDirectories(Path.of(config.dataDir));
            String h2Host = BlinkutConfig.env("H2_TCP_HOST", "127.0.0.1");
            int h2Port = BlinkutConfig.envInt("H2_TCP_PORT", 9092);
            String dbFile = Path.of(config.dataDir, "blinkut-h2").toAbsolutePath().toString().replace("\\", "/");
            String url = "jdbc:h2:tcp://" + h2Host + ":" + h2Port + "/" + dbFile
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;LOCK_TIMEOUT=15000";
            hc.setJdbcUrl(url);
            hc.setUsername("sa");
            hc.setPassword("");
            hc.setDriverClassName("org.h2.Driver");
            hc.setMaximumPoolSize(poolSize);
        }
        return new HikariDataSource(hc);
    }

    static int resolvePoolSize(int explicitPoolSize, String serviceName) {
        if (explicitPoolSize > 0) return explicitPoolSize;
        if (serviceName == null) return 8;
        if (serviceName.contains("inventory")) return 12;
        if (serviceName.contains("checkout")) return 8;
        if (serviceName.contains("catalog")) return 6;
        if (serviceName.contains("notification")) return 4;
        return 6;
    }

    private static ParsedPg parsePostgresUrl(String url) {
        // Supports postgres://user:pass@host:port/db and postgresql://user:pass@host:port/db
        if (url.startsWith("postgres://") || url.startsWith("postgresql://")) {
            java.net.URI uri = java.net.URI.create(url);
            int port = uri.getPort() > 0 ? uri.getPort() : 5432;
            String query = uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "";
            String jdbc = "jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getRawPath() + query;
            String user = null;
            String pass = null;
            if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
                int colon = uri.getUserInfo().indexOf(':');
                if (colon >= 0) {
                    user = java.net.URLDecoder.decode(uri.getUserInfo().substring(0, colon), java.nio.charset.StandardCharsets.UTF_8);
                    pass = java.net.URLDecoder.decode(uri.getUserInfo().substring(colon + 1), java.nio.charset.StandardCharsets.UTF_8);
                } else {
                    user = java.net.URLDecoder.decode(uri.getUserInfo(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
            return new ParsedPg(jdbc, user, pass);
        }
        return new ParsedPg(url, null, null);
    }

    private record ParsedPg(String jdbcUrl, String user, String password) {}
}
