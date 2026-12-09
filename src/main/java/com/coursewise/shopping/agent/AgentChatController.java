package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * #14330 / FR-A-12 / API-40：商家智能体答疑 {@code POST /api/agent/chat}。
 *
 * <p>请求：{@code {session_id, question, context:{product_id, history}}}；
 * 响应：{@code {session_id, answer, products}}。
 *
 * <p><b>不校验 Idempotency-Key</b>：chat 是只读问答，不产生业务数据，BR-76 约束的是
 * "会重复创建会话或订单"的 POST。这里仍然接受请求头（平台统一携带时不报错），
 * 但不据此缓存响应——同一会话连问两次同样的问题，应当得到两次真实回答。
 *
 * <p><b>不校验 API-Version</b>：本端点被登记为阶段 4 的独立能力，平台侧早期联调时
 * 可能尚未统一携带版本头；鉴权（Bearer）仍然强制。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentChatController {

    private final AgentAuthService auth;
    private final MerchantChatService chat;
    private final ObjectMapper mapper;

    public AgentChatController(AgentAuthService auth, MerchantChatService chat, ObjectMapper mapper) {
        this.auth = auth;
        this.chat = chat;
        this.mapper = mapper;
    }

    @PostMapping(value = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode chat(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody(required = false) JsonNode body) {

        auth.requireAgent(authorization);

        if (body == null || !body.isObject()) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, "请求体必须为 JSON 对象", "body");
        }
        String sessionId = text(body, "session_id");
        if (sessionId == null) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, "session_id 不能为空", "session_id");
        }
        String question = text(body, "question");
        if (question == null) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, "question 不能为空", "question");
        }
        if (question.length() > 2000) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, "question 长度不得超过 2000 字符", "question");
        }
        return chat.chat(sessionId, question, body.path("context"));
    }

    /** 取字符串字段：缺失、null、空白、非文本一律视为 null。 */
    private String text(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isTextual()) return null;
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }
}
