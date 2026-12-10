package com.coursewise.shopping;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 从没有邮箱和会话关联字段的旧 SQLite 启动，防止只在新库测试而遗漏 ALTER TABLE 兼容性。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentCheckoutSchemaUpgradeTest {
    private static final Path ROOT = legacyDatabase();

    private static Path legacyDatabase() {
        try {
            Path root = Files.createTempDirectory("checkout-schema-upgrade");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("legacy.db"));
                 var sql = connection.createStatement()) {
                sql.execute("""
                        CREATE TABLE customer(id INTEGER PRIMARY KEY AUTOINCREMENT, username VARCHAR(64) NOT NULL UNIQUE,
                          password_hash VARCHAR(255) NOT NULL, phone VARCHAR(32) NOT NULL,
                          default_place VARCHAR(200), registered_at VARCHAR(32) NOT NULL)
                        """);
                sql.execute("INSERT INTO customer VALUES(1,'legacy-buyer','legacy-hash','123',NULL,'2026-12-09T00:00:00Z')");
                sql.execute("""
                        CREATE TABLE orders(id INTEGER PRIMARY KEY AUTOINCREMENT, customer_id BIGINT NOT NULL,
                          total_cents BIGINT NOT NULL, status VARCHAR(16) NOT NULL, created_at VARCHAR(32) NOT NULL,
                          pay_channel VARCHAR(16), shipped_at VARCHAR(32), ship_company VARCHAR(16),
                          tracking_no VARCHAR(64), payment_captured BOOLEAN, address_snapshot VARCHAR(200))
                        """);
                sql.execute("INSERT INTO orders VALUES(1,1,100,'placed','2026-12-09T00:00:00Z',NULL,NULL,NULL,NULL,0,'legacy address')");
            }
            return root;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("legacy.db"));
        p.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        p.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        p.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        p.add("shopping.agent.llm.api-key", () -> "");
    }

    @Autowired JdbcTemplate jdbc;

    @Test
    void upgradeAddsColumnsAndIndexesWithoutLosingExistingCustomersOrOrders() {
        assertEquals("legacy-buyer", jdbc.queryForObject("SELECT username FROM customer WHERE id=1", String.class));
        assertEquals(100L, jdbc.queryForObject("SELECT total_cents FROM orders WHERE id=1", Long.class));
        List<String> columns = jdbc.query("PRAGMA table_info(customer)", (rs, row) -> rs.getString("name"));
        assertTrue(columns.containsAll(List.of("email", "nickname", "pending_claim")));
        assertTrue(jdbc.query("PRAGMA table_info(orders)", (rs, row) -> rs.getString("name")).contains("checkout_session_id"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='uk_customer_email'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='uk_orders_checkout_session'", Integer.class));
    }

    @Test
    void upgradedDatabaseEnforcesUniqueEmailAndCheckoutSession() {
        jdbc.update("UPDATE customer SET email='legacy@example.com' WHERE id=1");
        var emailFailure = assertThrows(DataAccessException.class, () -> jdbc.update("""
                INSERT INTO customer(username,password_hash,phone,registered_at,email)
                VALUES('duplicate','hash','123','2026-12-09T00:00:00Z','legacy@example.com')
                """));
        assertTrue(emailFailure.getMessage().contains("UNIQUE constraint failed: customer.email"));
        jdbc.update("UPDATE orders SET checkout_session_id='cs_legacy' WHERE id=1");
        var orderFailure = assertThrows(DataAccessException.class, () -> jdbc.update("""
                INSERT INTO orders(customer_id,total_cents,status,created_at,checkout_session_id)
                VALUES(1,100,'placed','2026-12-09T00:00:00Z','cs_legacy')
                """));
        assertTrue(orderFailure.getMessage().contains("UNIQUE constraint failed: orders.checkout_session_id"));
    }
}
