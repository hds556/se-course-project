package com.coursewise.shopping.aftersale;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

@Entity
@Table(name = "after_sale_request",
        uniqueConstraints = @UniqueConstraint(name = "uq_after_sale_pending_line",
                columnNames = {"order_item_id", "pending_slot"}),
        indexes = @Index(name = "idx_after_sale_customer", columnList = "customer_id, id"))
class AfterSaleRequest {
    enum Status {
        pending("待处理"), completed("已完成"), closed("已关闭");
        final String label;
        Status(String label) { this.label = label; }
    }

    enum Resolution {
        refund("仅退款"), return_refund("退货退款"), exchange("换货完成");
        final String label;
        Resolution(String label) { this.label = label; }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    @Column(name = "order_id", nullable = false)
    long orderId;
    @Column(name = "order_item_id", nullable = false)
    long orderItemId;
    @Column(name = "customer_id", nullable = false)
    long customerId;
    @Column(nullable = false, length = 128)
    String title;
    @Column(length = 4000)
    String description;
    @Column(name = "image_keys", nullable = false, columnDefinition = "TEXT")
    String imageKeys;
    @Column(nullable = false, length = 16)
    @Enumerated(EnumType.STRING)
    Status status = Status.pending;
    // SQLite allows several nulls in a unique key. Only active applications take slot 1.
    @Column(name = "pending_slot")
    Integer pendingSlot = 1;
    @Column(name = "created_at", nullable = false)
    Instant createdAt;
    @Column(name = "completed_at")
    Instant completedAt;
    @Column(length = 16)
    @Enumerated(EnumType.STRING)
    Resolution resolution;
    @Column(name = "refund_reused", nullable = false)
    boolean refundReused;
    @Column(name = "restored_quantity", nullable = false)
    int restoredQuantity;

    protected AfterSaleRequest() {}

    void finish(Status next, Instant time) {
        status = next;
        pendingSlot = null;
        completedAt = time;
    }
}
