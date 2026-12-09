package com.coursewise.shopping.agent;

import jakarta.persistence.*;

/** 完整会话快照持久化；创建/更新不预占库存。 */
@Entity
@Table(name = "agent_checkout_session")
public class CheckoutSessionEntity {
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
