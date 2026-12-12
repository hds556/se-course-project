package com.coursewise.shopping.agent;

import jakarta.persistence.*;

/**
 * C：协议购物车完整快照持久化（#14322~#14325）。
 *
 * <p>与 {@link CheckoutSessionEntity} 同构：整份购物车状态以 JSON 存 {@code state_json}，
 * 创建/更新/取消只改本表，不预占、不扣减库存（BR-02：购物车不占不锁）。
 * 取消通过把状态置为 {@code canceled} 表达，检索时按不存在处理（404 CART_NOT_FOUND）。
 */
@Entity
@Table(name = "agent_cart_session")
public class CartSessionEntity {
    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "state_json", nullable = false, columnDefinition = "TEXT")
    private String stateJson;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getStateJson() { return stateJson; }
    public void setStateJson(String stateJson) { this.stateJson = stateJson; }
}
