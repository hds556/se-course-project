package com.coursewise.shopping.agent;

import jakarta.persistence.*;

/**
 * C：购物车写操作的幂等重放记录，与 {@link CheckoutReplayEntity} 同构。
 *
 * <p>与业务写入同事务保存，重启后仍可重放。id 为「调用方 + 操作 + 幂等键」的 SHA-256，
 * 不存密钥本身；fingerprint 用于识别「同一键不同请求体」的误用（409）。
 */
@Entity
@Table(name = "agent_cart_replay")
public class CartReplayEntity {
    @Id
    @Column(length = 64)
    private String id;
    @Column(nullable = false, length = 64)
    private String fingerprint;
    @Column(nullable = false)
    private int status;
    @Column(name = "response_json", nullable = false, columnDefinition = "TEXT")
    private String responseJson;

    public String getId() { return id; }
    public void setId(String value) { id = value; }
    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String value) { fingerprint = value; }
    public int getStatus() { return status; }
    public void setStatus(int value) { status = value; }
    public String getResponseJson() { return responseJson; }
    public void setResponseJson(String value) { responseJson = value; }
}
