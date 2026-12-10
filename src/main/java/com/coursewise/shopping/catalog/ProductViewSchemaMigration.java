package com.coursewise.shopping.catalog;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 兼容旧版 SQLite 数据库：Hibernate {@code ddl-auto=update} 补齐 {@code view_count} 列后，
 * 显式补齐空值默认值与热度排序索引、浏览去重唯一索引。
 */
@Component
@Order(-90)
public class ProductViewSchemaMigration implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public ProductViewSchemaMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        jdbc.execute("UPDATE product SET view_count = 0 WHERE view_count IS NULL");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_product_view_count ON product(view_count)");
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_product_view_dedup_customer_product "
                + "ON product_view_dedup(customer_id, product_id)");
    }
}
