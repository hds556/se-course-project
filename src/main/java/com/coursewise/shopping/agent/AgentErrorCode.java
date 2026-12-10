package com.coursewise.shopping.agent;

import org.springframework.http.HttpStatus;

/**
 * 智能体链路统一错误码（SRS BR-81）。共 8 个，与 HTTP 状态码一一绑定。
 *
 * <p><b>为什么单独定义一套：</b>SRS BR-80 / BR-81 要求智能体侧错误对象形如
 * {@code {type, code, message, param}}，而既有 Web 端契约是 {@code {error, fieldErrors}}
 * （见 {@code catalog.ApiErrors} / {@code order.OrderErrors}）。两套形态必须<b>并存且互不影响</b>，
 * 因此智能体异常单独成类、单独由 {@link AgentErrors} 处理，绝不改动既有异常处理器。
 */
public enum AgentErrorCode {

    /** 鉴权失败：缺失 / 错误 / 未配置有效 key。 */
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "invalid_request"),
    /** 参数不合法：含 API-Version 不匹配、分页越界、请求体结构错误。 */
    INVALID_PARAMS(HttpStatus.BAD_REQUEST, "invalid_request"),
    /** 商品不存在（或不可售）。 */
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "invalid_request"),
    /** 库存不足（Cart / Checkout 使用）。 */
    STOCK_NOT_ENOUGH(HttpStatus.CONFLICT, "invalid_request"),
    /** 结算会话不存在（Checkout 使用）。 */
    SESSION_NOT_FOUND(HttpStatus.NOT_FOUND, "invalid_request"),
    /** 协议购物车不存在（Cart 使用）。 */
    CART_NOT_FOUND(HttpStatus.NOT_FOUND, "invalid_request"),
    /** 订单已存在，重复 complete（Checkout 使用）。 */
    ORDER_ALREADY_EXISTS(HttpStatus.CONFLICT, "request_not_idempotent"),
    /** 内部错误：含 chat 超时、上游模型不可用。 */
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "processing_error");

    private final HttpStatus status;
    private final String type;

    AgentErrorCode(HttpStatus status, String type) {
        this.status = status;
        this.type = type;
    }

    public HttpStatus status() {
        return status;
    }

    /** BR-80 的 {@code type} 取值：invalid_request / request_not_idempotent / processing_error。 */
    public String type() {
        return type;
    }
}
