package com.coursewise.shopping.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * 商品及其当前可售库存。下架成因由 status 区分，offlineAt 记录本次下架时间。
 */
@Entity
@Table(name = "product", indexes = {
        @Index(name = "idx_product_status", columnList = "status")
})
public class ProductEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description;

    @Column(name = "description_text", columnDefinition = "TEXT")
    private String descriptionText;

    @Column(name = "category_id")
    private Long categoryId;

    @Column(columnDefinition = "integer")
    private Long stock;

    @Column(name = "offline_at", length = 32)
    private String offlineAt;

    @Column(name = "images_json", columnDefinition = "TEXT")
    private String imagesJson;

    @jakarta.persistence.Version
    @Column(nullable = false, columnDefinition = "bigint default 0")
    private long version;

    /** 商品浏览量（FR-X-01 / IC-X-01）：纯统计字段，非负，不参与库存与订单计算。 */
    @Column(name = "view_count", nullable = false, columnDefinition = "bigint default 0")
    private long viewCount;

    public String getDescriptionText() { return descriptionText; }
    public void setDescriptionText(String value) { descriptionText = value; }
    public Long getCategoryId() { return categoryId; }
    public void setCategoryId(Long value) { categoryId = value; }
    public Long getStock() { return stock; }
    public void setStock(long value) { stock = value; }
    public String getOfflineAt() { return offlineAt; }
    public void setOfflineAt(String value) { offlineAt = value; }
    public String getImagesJson() { return imagesJson; }
    public void setImagesJson(String value) { imagesJson = value; }
    public long getVersion() { return version; }
    public long getViewCount() { return viewCount; }
    public void setViewCount(long value) {
        if (value < 0) throw new IllegalArgumentException("浏览量不能为负数");
        viewCount = value;
    }

    /** 形如 /uploads/p<时间戳>-<随机>.jpg */
    @Column(nullable = false, length = 255)
    private String image;

    /** 价格以"分"存储，避免浮点误差（BR-17：> 0、两位小数、人民币）。 */
    @Column(name = "price_cents", nullable = false)
    private long priceCents;

    @Column(nullable = false, length = 16)
    private ProductStatus status;

    /**
     * 当前"交易中"的意向 ID；为 null 表示没有正在进行的交易
     * V2.0 中冻结仅由交易模块发起，旧版无绑定冻结数据不自动转为有效交易。
     *
     * <p>刻意<b>不建外键</b>：交易失败处置时会先解绑、后结案，硬外键会挡住
     * 合法的中间态。一致性由 Service 层保证（对应原 tradingIntent() 逻辑）。
     */
    @Column(name = "trading_intent_id")
    private Long tradingIntentId;

    @Column(name = "created_at", nullable = false, length = 32)
    private String createdAt;

    /** 关键操作时间戳（BR-19）：进入冻结的时间。 */
    @Column(name = "frozen_at", length = 32)
    private String frozenAt;

    /** 交易结果，成功时为 "success"。 */
    @Column(length = 32)
    private String result;

    /** 关键操作时间戳（BR-19）：标记交易结果的时间。 */
    @Column(name = "result_at", length = 32)
    private String resultAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public long getPriceCents() {
        return priceCents;
    }

    public void setPriceCents(long priceCents) {
        this.priceCents = priceCents;
    }

    public ProductStatus getStatus() {
        return status;
    }

    public void setStatus(ProductStatus status) {
        this.status = status;
    }

    public Long getTradingIntentId() {
        return tradingIntentId;
    }

    public void setTradingIntentId(Long tradingIntentId) {
        this.tradingIntentId = tradingIntentId;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getFrozenAt() {
        return frozenAt;
    }

    public void setFrozenAt(String frozenAt) {
        this.frozenAt = frozenAt;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }

    public String getResultAt() {
        return resultAt;
    }

    public void setResultAt(String resultAt) {
        this.resultAt = resultAt;
    }

    /** 是否处于在售状态。 */
    public boolean isBuyable() {
        return status != null && status.isBuyable();
    }
}
