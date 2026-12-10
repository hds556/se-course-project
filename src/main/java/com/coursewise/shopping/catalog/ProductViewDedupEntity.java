package com.coursewise.shopping.catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** 已登录客户商品浏览去重记录（FR-X-01：同一客户对同一商品 24 小时内只计一次）。 */
@Entity
@Table(name = "product_view_dedup", uniqueConstraints = {
        @UniqueConstraint(name = "uk_product_view_dedup_customer_product", columnNames = {"customer_id", "product_id"})
})
public class ProductViewDedupEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "customer_id", nullable = false)
    private Long customerId;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    @Column(name = "last_viewed_at", nullable = false, length = 40)
    private String lastViewedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getCustomerId() { return customerId; }
    public void setCustomerId(Long customerId) { this.customerId = customerId; }
    public Long getProductId() { return productId; }
    public void setProductId(Long productId) { this.productId = productId; }
    public String getLastViewedAt() { return lastViewedAt; }
    public void setLastViewedAt(String lastViewedAt) { this.lastViewedAt = lastViewedAt; }
}
