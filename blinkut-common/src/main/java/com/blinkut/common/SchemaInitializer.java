package com.blinkut.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Portable DDL initializer working cleanly on both PostgreSQL 16 (production)
 * and H2 PostgreSQL-compatibility mode (zero-dependency local multi-JVM).
 */
@Component
public class SchemaInitializer {
    private final JdbcTemplate jdbc;

    public SchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void initSchemaAndSeed() {
        List<String> ddl = List.of(
                """
                CREATE TABLE IF NOT EXISTS stores (
                  store_id VARCHAR(128) PRIMARY KEY,
                  name VARCHAR(255) NOT NULL,
                  city VARCHAR(128) NOT NULL,
                  lat DOUBLE PRECISION NOT NULL,
                  lng DOUBLE PRECISION NOT NULL,
                  created_at VARCHAR(64) NOT NULL
                )""",
                """
                CREATE TABLE IF NOT EXISTS inventory (
                  store_id VARCHAR(128) NOT NULL,
                  product_id VARCHAR(128) NOT NULL,
                  name VARCHAR(255) NOT NULL DEFAULT '',
                  price_paise INT NOT NULL DEFAULT 99900,
                  total_stock INT NOT NULL CHECK (total_stock >= 0),
                  available INT NOT NULL CHECK (available >= 0),
                  reserved INT NOT NULL DEFAULT 0 CHECK (reserved >= 0),
                  sold INT NOT NULL DEFAULT 0 CHECK (sold >= 0),
                  product_seq BIGINT NOT NULL DEFAULT 0,
                  version BIGINT NOT NULL DEFAULT 1,
                  updated_at VARCHAR(64) NOT NULL,
                  PRIMARY KEY (store_id, product_id),
                  CHECK (available + reserved + sold = total_stock)
                )""",
                """
                CREATE TABLE IF NOT EXISTS reservations (
                  reservation_id VARCHAR(128) PRIMARY KEY,
                  store_id VARCHAR(128) NOT NULL,
                  product_id VARCHAR(128) NOT NULL,
                  user_id VARCHAR(128) NOT NULL,
                  qty INT NOT NULL CHECK (qty > 0),
                  status VARCHAR(32) NOT NULL,
                  expires_at VARCHAR(64) NOT NULL,
                  created_at VARCHAR(64) NOT NULL,
                  updated_at VARCHAR(64) NOT NULL
                )""",
                "CREATE INDEX IF NOT EXISTS idx_res_expiry ON reservations (status, expires_at)",
                """
                CREATE TABLE IF NOT EXISTS orders (
                  id VARCHAR(128) PRIMARY KEY,
                  reservation_id VARCHAR(128) NOT NULL UNIQUE,
                  user_id VARCHAR(128) NOT NULL,
                  store_id VARCHAR(128) NOT NULL,
                  product_id VARCHAR(128) NOT NULL,
                  qty INT NOT NULL CHECK (qty > 0),
                  amount_paise INT NOT NULL DEFAULT 99900,
                  status VARCHAR(32) NOT NULL,
                  payment_ref VARCHAR(128),
                  failure_reason VARCHAR(255),
                  correlation_id VARCHAR(128),
                  created_at VARCHAR(64) NOT NULL,
                  updated_at VARCHAR(64) NOT NULL
                )""",
                "CREATE INDEX IF NOT EXISTS idx_orders_status ON orders (status, created_at)",
                """
                CREATE TABLE IF NOT EXISTS idempotency_keys (
                  idem_key VARCHAR(255) PRIMARY KEY,
                  endpoint VARCHAR(128) NOT NULL,
                  request_hash VARCHAR(128) NOT NULL,
                  response_code INT NOT NULL,
                  response_body TEXT NOT NULL,
                  created_at VARCHAR(64) NOT NULL
                )""",
                """
                CREATE TABLE IF NOT EXISTS webhook_dedup (
                  event_id VARCHAR(255) PRIMARY KEY,
                  order_id VARCHAR(128) NOT NULL,
                  received_at VARCHAR(64) NOT NULL
                )""",
                """
                CREATE TABLE IF NOT EXISTS outbox (
                  id BIGSERIAL PRIMARY KEY,
                  event_id VARCHAR(255) NOT NULL UNIQUE,
                  event_type VARCHAR(128) NOT NULL,
                  partition_key VARCHAR(128) NOT NULL,
                  store_id VARCHAR(128),
                  product_id VARCHAR(128),
                  product_seq BIGINT NOT NULL DEFAULT 0,
                  correlation_id VARCHAR(128),
                  payload TEXT NOT NULL,
                  published INT NOT NULL DEFAULT 0,
                  attempts INT NOT NULL DEFAULT 0,
                  created_at VARCHAR(64) NOT NULL,
                  published_at VARCHAR(64)
                )""",
                "CREATE INDEX IF NOT EXISTS idx_outbox_pub ON outbox (published, id)",
                """
                CREATE TABLE IF NOT EXISTS processed_events (
                  consumer_group VARCHAR(128) NOT NULL,
                  event_id VARCHAR(255) NOT NULL,
                  processed_at VARCHAR(64) NOT NULL,
                  PRIMARY KEY (consumer_group, event_id)
                )""",
                """
                CREATE TABLE IF NOT EXISTS catalog_read_model (
                  store_id VARCHAR(128) NOT NULL,
                  product_id VARCHAR(128) NOT NULL,
                  name VARCHAR(255) NOT NULL,
                  price_paise INT NOT NULL DEFAULT 99900,
                  total_stock INT NOT NULL DEFAULT 0,
                  available INT NOT NULL DEFAULT 0,
                  reserved INT NOT NULL DEFAULT 0,
                  sold INT NOT NULL DEFAULT 0,
                  last_seq BIGINT NOT NULL DEFAULT 0,
                  updated_at VARCHAR(64) NOT NULL,
                  PRIMARY KEY (store_id, product_id)
                )""",
                """
                CREATE TABLE IF NOT EXISTS notifications (
                  id BIGSERIAL PRIMARY KEY,
                  event_id VARCHAR(255) NOT NULL UNIQUE,
                  order_id VARCHAR(128),
                  user_id VARCHAR(128),
                  channel VARCHAR(32) NOT NULL DEFAULT 'push',
                  message TEXT NOT NULL,
                  status VARCHAR(32) NOT NULL DEFAULT 'SENT',
                  created_at VARCHAR(64) NOT NULL
                )""",
                """
                CREATE TABLE IF NOT EXISTS sales_events (
                  id BIGSERIAL PRIMARY KEY,
                  event_id VARCHAR(255) NOT NULL UNIQUE,
                  store_id VARCHAR(128) NOT NULL,
                  product_id VARCHAR(128) NOT NULL,
                  qty INT NOT NULL,
                  sold_at VARCHAR(64) NOT NULL
                )""",
                """
                CREATE TABLE IF NOT EXISTS dlq_messages (
                  id BIGSERIAL PRIMARY KEY,
                  consumer_group VARCHAR(128) NOT NULL,
                  stream_name VARCHAR(128) NOT NULL,
                  event_id VARCHAR(255) NOT NULL,
                  event_type VARCHAR(128) NOT NULL,
                  envelope TEXT NOT NULL,
                  error_message TEXT NOT NULL,
                  retries INT NOT NULL DEFAULT 0,
                  status VARCHAR(32) NOT NULL DEFAULT 'DEAD',
                  created_at VARCHAR(64) NOT NULL,
                  replayed_at VARCHAR(64)
                )""",
                """
                CREATE TABLE IF NOT EXISTS event_stream (
                  id BIGSERIAL PRIMARY KEY,
                  stream_name VARCHAR(128) NOT NULL,
                  event_id VARCHAR(255) NOT NULL UNIQUE,
                  partition_key VARCHAR(128) NOT NULL,
                  event_type VARCHAR(128) NOT NULL,
                  envelope TEXT NOT NULL,
                  created_at VARCHAR(64) NOT NULL
                )""",
                "CREATE INDEX IF NOT EXISTS idx_stream_name_id ON event_stream (stream_name, id)",
                """
                CREATE TABLE IF NOT EXISTS consumer_offsets (
                  consumer_group VARCHAR(128) NOT NULL,
                  stream_name VARCHAR(128) NOT NULL,
                  last_id BIGINT NOT NULL DEFAULT 0,
                  updated_at VARCHAR(64) NOT NULL,
                  PRIMARY KEY (consumer_group, stream_name)
                )"""
        );
        for (String stmt : ddl) {
            jdbc.execute(stmt);
        }

        // Seed default 5 dark stores & 5 flash products if empty
        String now = Instant.now().toString();
        Object[][] stores = {
                {"store-1", "Indiranagar Dark Store", "Bengaluru", 12.9784, 77.6408},
                {"store-2", "Koramangala Dark Store", "Bengaluru", 12.9352, 77.6245},
                {"store-3", "HSR Layout Dark Store", "Bengaluru", 12.9121, 77.6446},
                {"store-4", "Whitefield Dark Store", "Bengaluru", 12.9698, 77.7500},
                {"store-5", "Bandra West Dark Store", "Mumbai", 19.0596, 72.8295},
        };
        for (Object[] s : stores) {
            jdbc.update("""
                    INSERT INTO stores (store_id, name, city, lat, lng, created_at)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, s[0], s[1], s[2], s[3], s[4], now);
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM inventory", Integer.class);
        if (count == null || count == 0) {
            Object[][] products = {
                    {"iphone-16", "iPhone 16 Pro Flash Drop", 11990000},
                    {"ps5-slim", "PlayStation 5 Slim Bundle", 4499000},
                    {"airpods-pro", "AirPods Pro (2nd Gen)", 1999000},
                    {"dyson-airwrap", "Dyson Airwrap Multi-Styler", 3999000},
                    {"oneplus-13", "OnePlus 13 5G Festival Ed.", 6499000},
            };
            for (Object[] s : stores) {
                for (Object[] p : products) {
                    jdbc.update("""
                            INSERT INTO inventory (store_id, product_id, name, price_paise, total_stock, available, reserved, sold, product_seq, version, updated_at)
                            VALUES (?, ?, ?, ?, 100, 100, 0, 0, 1, 1, ?) ON CONFLICT DO NOTHING
                            """, s[0], p[0], p[1], p[2], now);
                    jdbc.update("""
                            INSERT INTO catalog_read_model (store_id, product_id, name, price_paise, total_stock, available, reserved, sold, last_seq, updated_at)
                            VALUES (?, ?, ?, ?, 100, 100, 0, 0, 1, ?) ON CONFLICT DO NOTHING
                            """, s[0], p[0], p[1], p[2], now);
                }
            }
        }
    }
}
