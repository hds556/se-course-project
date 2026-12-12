package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * C：复用协议四字段错误，并在状态冲突/幂等误用时允许覆盖 HTTP 状态码。
 *
 * <p>与 {@link CheckoutException} 同构：继承 {@link AgentException}，因此由
 * {@link AgentErrors} 统一渲染；购物车场景不需要附回订单，仅保留可选的权威会话快照。
 */
public class CartException extends AgentException {
    private final HttpStatus status;
    private final ObjectNode cart;

    public CartException(AgentErrorCode code, HttpStatus status, String message,
                         String param, ObjectNode cart) {
        super(code, message, param);
        this.status = status;
        this.cart = cart;
    }

    @Override public HttpStatus status() { return status; }

    @Override public Map<String, Object> body() {
        Map<String, Object> result = super.body();
        if (cart != null) result.put("cart", cart);
        return result;
    }
}
