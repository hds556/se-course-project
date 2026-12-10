package com.coursewise.shopping.agent;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Hibernate 先补普通列，再显式创建唯一索引。
 * SQLite 不支持 ADD COLUMN ... UNIQUE；Hibernate 对旧表的唯一约束迁移也不能保证建索引。
 * 重复启动安全；若发现冲突数据则启动失败，防止悄悄失去唯一性保护。
 */
@Component
@Order(-100)
public class CheckoutSchemaMigration implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public CheckoutSchemaMigration(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_customer_email ON customer(email)");
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_orders_checkout_session ON orders(checkout_session_id)");
    }
}
