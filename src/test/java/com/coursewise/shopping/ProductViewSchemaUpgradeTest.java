package com.coursewise.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #14342 旧 SQLite 数据库升级验证：从缺少 {@code view_count} 列与去重表的旧库启动，
 * 验证历史商品完整保留、浏览量自动补 0、索引建全且热度计数与排序立即可用。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProductViewSchemaUpgradeTest {
    private static final Path ROOT = legacyDatabase();

    private static Path legacyDatabase() {
        try {
            Path root = Files.createTempDirectory("product-view-schema-upgrade");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("legacy.db"));
                 var sql = connection.createStatement()) {
                sql.execute("""
                        CREATE TABLE category(id INTEGER PRIMARY KEY AUTOINCREMENT,
                          name VARCHAR(64) NOT NULL, parent_id BIGINT)
                        """);
                sql.execute("INSERT INTO category(id, name, parent_id) VALUES (1, '数码配件', NULL)");
                sql.execute("INSERT INTO category(id, name, parent_id) VALUES (2, '数据线', 1)");
                sql.execute("""
                        CREATE TABLE product(id INTEGER PRIMARY KEY AUTOINCREMENT,
                          name VARCHAR(128) NOT NULL, description TEXT NOT NULL, description_text TEXT,
                          category_id BIGINT, stock INTEGER, offline_at VARCHAR(32), images_json TEXT,
                          version BIGINT NOT NULL DEFAULT 0, image VARCHAR(255) NOT NULL,
                          price_cents BIGINT NOT NULL, status VARCHAR(16) NOT NULL,
                          trading_intent_id BIGINT, created_at VARCHAR(32) NOT NULL,
                          frozen_at VARCHAR(32), result VARCHAR(32), result_at VARCHAR(32))
                        """);
                sql.execute("""
                        INSERT INTO product(id, name, description, description_text, category_id, stock,
                          images_json, version, image, price_cents, status, created_at)
                        VALUES (10, '旧版编制数据线', '<p>1米快充线</p>', '1米快充线', 2, 15,
                          '[]', 0, '', 2900, 'active', '2026-12-01T00:00:00Z')
                        """);
                sql.execute("""
                        INSERT INTO product(id, name, description, description_text, category_id, stock,
                          images_json, version, image, price_cents, status, created_at)
                        VALUES (11, '新版磁吸充电头', '<p>30W快充</p>', '30W快充', 2, 8,
                          '[]', 0, '', 5900, 'active', '2026-12-02T00:00:00Z')
                        """);
            }
            return root;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("legacy.db"));
        p.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        p.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        p.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        p.add("shopping.agent.llm.api-key", () -> "");
        p.add("logging.level.root", () -> "WARN");
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void upgradePreservesProductsDefaultsViewCountToZeroAndSupportsHotSort() throws Exception {
        List<String> productCols = jdbc.query("PRAGMA table_info(product)", (rs, row) -> rs.getString("name"));
        assertTrue(productCols.contains("view_count"));
        assertEquals(0L, jdbc.queryForObject("SELECT view_count FROM product WHERE id=10", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT view_count FROM product WHERE id=11", Long.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_product_view_count'",
                Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='uk_product_view_dedup_customer_product'",
                Integer.class));

        // 浏览较早发布的商品 10，使其浏览量变为 1
        HttpResponse<String> detail = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/products/10")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, detail.statusCode(), detail.body());
        assertEquals(1L, mapper.readTree(detail.body()).path("viewCount").asLong());

        // 默认排序仍为最新发布（11 在前），按热度排序则为 10 在前
        JsonNode defaultList = mapper.readTree(http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/products")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(11L, defaultList.path("items").get(0).path("id").asLong());

        JsonNode hotList = mapper.readTree(http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/products?sort=hot")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(10L, hotList.path("items").get(0).path("id").asLong());
    }
}
