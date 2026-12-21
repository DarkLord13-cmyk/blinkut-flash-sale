package com.blinkut.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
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
    public DataSource dataSource(BlinkutConfig config) throws Exception {
        HikariConfig hc = new HikariConfig();
        if ("postgres".equalsIgnoreCase(config.storageMode)) {
            String raw = BlinkutConfig.env("DATABASE_URL", "jdbc:postgresql://127.0.0.1:5432/blinkut");
            String jdbcUrl = raw.startsWith("jdbc:") ? raw : toJdbcPostgres(raw);
            hc.setJdbcUrl(jdbcUrl);
            hc.setUsername(BlinkutConfig.env("DB_USER", "blinkut"));
            hc.setPassword(BlinkutConfig.env("DB_PASS", "blinkut_pass"));
            hc.setDriverClassName("org.postgresql.Driver");
            hc.setMaximumPoolSize(20);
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
            hc.setMaximumPoolSize(20);
        }
        return new HikariDataSource(hc);
    }

    private static String toJdbcPostgres(String url) {
        // Converts postgres://user:pass@host:port/db -> jdbc:postgresql://host:port/db
        if (url.startsWith("postgres://")) {
            int at = url.indexOf('@');
            if (at > 0) return "jdbc:postgresql://" + url.substring(at + 1);
            return "jdbc:postgresql://" + url.substring("postgres://".length());
        }
        return url;
    }
}
