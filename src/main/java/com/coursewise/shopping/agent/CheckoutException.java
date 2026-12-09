package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.Map;

/** 复用协议四字段错误，并在状态冲突时附回权威会话及原订单。 */
public class CheckoutException extends AgentException {
    private final HttpStatus status;
    private final ObjectNode session;

    public CheckoutException(AgentErrorCode code, HttpStatus status, String message,
                             String param, ObjectNode session) {
        super(code, message, param);
        this.status = status;
        this.session = session;
    }

    @Override public HttpStatus status() { return status; }

    @Override public Map<String, Object> body() {
        Map<String, Object> result = super.body();
        if (session != null) {
            result.put("checkout_session", session);
            if (session.has("order")) result.put("order", session.get("order"));
        }
        return result;
    }
}
