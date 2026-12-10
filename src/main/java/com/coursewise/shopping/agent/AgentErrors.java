package com.coursewise.shopping.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 智能体异常 → BR-80 统一错误对象 {@code {type, code, message, param}}。
 *
 * <p>只处理 {@link AgentException}，不触碰任何既有异常类型，因此 Web 端
 * （{@code {error, fieldErrors}} 形态）完全不受影响。
 */
@RestControllerAdvice
public class AgentErrors {

    private static final Logger log = LoggerFactory.getLogger(AgentErrors.class);

    @ExceptionHandler(AgentException.class)
    public ResponseEntity<Object> handle(AgentException e) {
        return ResponseEntity.status(e.status()).body(e.body());
    }

    /**
     * chat 等场景的兜底：任何未预期异常都归为 500 / INTERNAL_ERROR，
     * 而不是让默认错误页返回 HTML 或 Web 端形态（BR-95：chat 超时按 500 处理）。
     */
    @ExceptionHandler(AgentFailure.class)
    public ResponseEntity<Object> failure(AgentFailure e) {
        log.warn("智能体链路内部错误: {}", e.getMessage(), e.getCause());
        return ResponseEntity.status(AgentErrorCode.INTERNAL_ERROR.status())
                .body(new AgentException(AgentErrorCode.INTERNAL_ERROR,
                        e.getMessage() == null ? "服务暂时不可用" : e.getMessage(), e.getParam()).body());
    }

    /** 智能体链路内部错误的轻量包装，避免把上游细节泄露给调用方。 */
    public static class AgentFailure extends RuntimeException {
        private final String param;

        public AgentFailure(String message, String param, Throwable cause) {
            super(message, cause);
            this.param = param;
        }

        public String getParam() {
            return param;
        }
    }
}
