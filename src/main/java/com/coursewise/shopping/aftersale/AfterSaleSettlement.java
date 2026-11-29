package com.coursewise.shopping.aftersale;

import com.coursewise.shopping.domain.PayChannel;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** One simulated original-channel refund receipt per order line. */
@Entity
@Table(name = "after_sale_settlement")
class AfterSaleSettlement {
    @Id
    @Column(name = "order_item_id")
    Long orderItemId;
    @Column(name = "pay_channel", nullable = false, length = 16)
    PayChannel payChannel;
    @Column(name = "amount_cents", nullable = false)
    long amountCents;
    @Column(name = "refunded_at", nullable = false)
    Instant refundedAt;
    @Column(name = "stock_restored", nullable = false)
    boolean stockRestored;

    protected AfterSaleSettlement() {}

    AfterSaleSettlement(long orderItemId, PayChannel payChannel, long amountCents, Instant refundedAt) {
        this.orderItemId = orderItemId;
        this.payChannel = payChannel;
        this.amountCents = amountCents;
        this.refundedAt = refundedAt;
    }
}
