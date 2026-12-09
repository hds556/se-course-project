package com.coursewise.shopping.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.*;

/** 仅作用于 Checkout，避免 JSON 解析错误被 Web 端异常处理器转换成另一种格式。 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = CheckoutController.class)
public class CheckoutErrors {
    private static final Logger log = LoggerFactory.getLogger(CheckoutErrors.class);

    @ExceptionHandler(AgentException.class)
    public ResponseEntity<?> agent(AgentException e) {
        return ResponseEntity.status(e.status()).cacheControl(org.springframework.http.CacheControl.noStore()).body(e.body());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    public ResponseEntity<?> input(Exception e) {
        return agent(new AgentException(AgentErrorCode.INVALID_PARAMS, "请求体必须为有效 JSON 对象", "body"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> failure(Exception e) {
        log.error("结算事务失败，已回滚", e);
        return agent(new AgentException(AgentErrorCode.INTERNAL_ERROR, "结算暂时不可用，请稍后重试", null));
    }
}
