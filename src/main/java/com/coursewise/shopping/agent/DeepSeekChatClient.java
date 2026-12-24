package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 国产大模型调用（SRS §2.3-7：必须使用国产大模型）。
 *
 * <p>默认对接<b>硅基流动</b>的 OpenAI 兼容 {@code /chat/completions}，模型
 * {@code Qwen/Qwen2.5-7B-Instruct}（阿里通义千问，国产模型）。换用 DeepSeek 等其他国产模型时
 * 只改 {@code shopping.agent.llm.*} 配置，本类无需改动。
 *
 * <p>超时策略对齐 BR-95：整体超时默认 9 秒，超时即抛 {@link AgentErrors.AgentFailure}，
 * 由 {@link AgentErrors} 转成 500 / INTERNAL_ERROR。
 */
@Component
public class DeepSeekChatClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekChatClient.class);

    /** 一条对话消息。 */
    public record Message(String role, String content) {}

    private final AgentProperties properties;
    private final ObjectMapper mapper;
    private volatile HttpClient client;

    public DeepSeekChatClient(AgentProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    public boolean configured() {
        return properties.getLlm().configured();
    }

    /**
     * 发起一次非流式对话（使用配置的默认超时与温度）。
     *
     * @return 模型回复正文（{@code choices[0].message.content}）
     * @throws AgentErrors.AgentFailure 上游不可用 / 超时 / 响应格式异常
     */
    public String complete(List<Message> messages) {
        return complete(messages, null, null);
    }

    /**
     * 发起一次带超时与温度覆盖的非流式对话。
     *
     * <p>商家智能体的两阶段流水线（问题分析 / 组织回答）共用同一个模型与同一个客户端，
     * 只是各自需要独立的超时预算：分析阶段快了可提前结束，慢了要及时放弃并回退规则分析，
     * 不能把整体 10 秒预算吃光（BR-95）。因此这里允许调用方显式传入单次超时。
     *
     * @param timeout     单次调用超时；为 null 时用配置默认值
     * @param temperature 覆盖温度；为 null 时用配置默认值
     */
    public String complete(List<Message> messages, Duration timeout, Double temperature) {
        AgentProperties.Llm llm = properties.getLlm();
        if (!llm.configured()) {
            throw new AgentErrors.AgentFailure("大模型未配置", "llm", null);
        }
        Duration effectiveTimeout = timeout == null ? llm.getTimeout() : timeout;
        double effectiveTemperature = temperature == null ? llm.getTemperature() : temperature;
        String url = trimTrailingSlash(llm.getBaseUrl()) + "/chat/completions";

        ObjectNode payload = mapper.createObjectNode();
        payload.put("model", llm.getModel());
        ArrayNode array = payload.putArray("messages");
        for (Message message : messages) {
            array.addObject().put("role", message.role()).put("content", message.content());
        }
        payload.put("temperature", effectiveTemperature);
        payload.put("max_tokens", llm.getMaxTokens());
        payload.put("stream", false);

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(effectiveTimeout)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + llm.getApiKey())
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload),
                            StandardCharsets.UTF_8))
                    .build();
        } catch (IOException e) {
            throw new AgentErrors.AgentFailure("构造大模型请求失败", "llm", e);
        }

        HttpResponse<String> response;
        try {
            response = httpClient(llm).send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new AgentErrors.AgentFailure("大模型响应超时", "llm", e);
        } catch (java.net.ConnectException e) {
            // 连接阶段失败（偶发 DNS / 建连抖动）重试一次；整体仍在 llm.timeout 预算内
            log.debug("大模型连接失败，重试一次: {}", e.getMessage());
            try {
                response = httpClient(llm).send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.http.HttpTimeoutException se) {
                throw new AgentErrors.AgentFailure("大模型响应超时", "llm", se);
            } catch (IOException se) {
                throw new AgentErrors.AgentFailure("调用大模型失败", "llm", se);
            } catch (InterruptedException se) {
                Thread.currentThread().interrupt();
                throw new AgentErrors.AgentFailure("调用大模型被中断", "llm", se);
            }
        } catch (IOException e) {
            throw new AgentErrors.AgentFailure("调用大模型失败", "llm", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentErrors.AgentFailure("调用大模型被中断", "llm", e);
        }

        // 上游 5xx（硅基流动偶发过载）重试一次，仍是同一次「chat 请求」内的重试
        if (response.statusCode() >= 500) {
            log.debug("大模型返回 {}，重试一次", response.statusCode());
            try {
                response = httpClient(llm).send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException | InterruptedException se) {
                if (se instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new AgentErrors.AgentFailure("调用大模型失败", "llm", se);
            }
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            log.warn("大模型返回非 2xx: {} body={}", response.statusCode(), abbreviate(response.body()));
            throw new AgentErrors.AgentFailure("大模型服务暂时不可用（HTTP " + response.statusCode() + "）", "llm", null);
        }

        return extractContent(response.body());
    }

    private String extractContent(String body) {
        try {
            JsonNode root = mapper.readTree(body == null ? "{}" : body);
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (!content.isTextual() || content.asText().isBlank()) {
                log.warn("大模型响应缺少 content: {}", abbreviate(body));
                throw new AgentErrors.AgentFailure("大模型未返回有效回答", "llm", null);
            }
            return content.asText().trim();
        } catch (IOException e) {
            throw new AgentErrors.AgentFailure("大模型响应解析失败", "llm", e);
        }
    }

    private HttpClient httpClient(AgentProperties.Llm llm) {
        HttpClient current = client;
        if (current == null) {
            synchronized (this) {
                current = client;
                if (current == null) {
                    client = current = HttpClient.newBuilder()
                            .connectTimeout(captureConnectTimeout(llm))
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build();
                }
            }
        }
        return current;
    }

    private Duration captureConnectTimeout(AgentProperties.Llm llm) {
        Duration value = llm.getConnectTimeout();
        return value == null ? Duration.ofSeconds(3) : value;
    }

    private String trimTrailingSlash(String value) {
        String result = value == null ? "" : value.trim();
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    private String abbreviate(String value) {
        if (value == null) return "";
        return value.length() <= 300 ? value : value.substring(0, 300) + "…";
    }
}
