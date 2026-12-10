package com.coursewise.shopping.agent;

import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 智能体链路的业务异常（SRS BR-80）。
 *
 * <p>携带四要素 {@code type / code / message / param}，由 {@link AgentErrors} 统一转为响应体。
 * <b>刻意不继承</b> {@code ResponseStatusException}：一旦继承，既有
 * {@code catalog.ApiErrors} 里的 {@code @ExceptionHandler(ResponseStatusException.class)}
 * 会抢先命中，把智能体错误渲染成 Web 端的 {@code {error}} 形态，破坏 BR-80。
 */
public class AgentException extends RuntimeException {

    private final AgentErrorCode code;
    private final String param;

    public AgentException(AgentErrorCode code, String message, String param) {
        super(message);
        this.code = code;
        this.param = param;
    }

    public AgentErrorCode code() {
        return code;
    }

    /** 出错位置，如 {@code line_items[1].quantity}、{@code header.API-Version}；无则为 {@code null}。 */
    public String param() {
        return param;
    }

    public HttpStatus status() {
        return code.status();
    }

    /** BR-80 规定的响应体，字段顺序固定，便于人工核对与自动化断言。 */
    public Map<String, Object> body() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", code.type());
        body.put("code", code.name());
        body.put("message", getMessage() == null ? code.name() : getMessage());
        body.put("param", param);
        return body;
    }
}
