package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * #14320 / FR-A-01 / API-29：智能体发现文档 {@code GET /.well-known/acp.json}。
 *
 * <p><b>公开可访问、不要求鉴权</b>——这是唯一不带 Bearer 的智能体端点（BR-75），
 * 因此它没有走 {@link AgentAuthService}，也不套 {@link AgentVersions}
 * （发现文档本身就是调用方获知版本的地方，先校验版本会形成死锁）。
 *
 * <p>必须给出五个顶层字段 {@code name / protocol / transports / capabilities / endpoints}，
 * 其中 {@code endpoints} 三个地址与本系统实际接口一致；基地址来自
 * {@link AgentBaseUrl}（配置优先，未配置时按请求推导）。
 */
@RestController
public class AgentDiscoveryController {

    private final AgentProperties properties;
    private final AgentBaseUrl baseUrl;
    private final AgentProductFeed productFeed;
    private final ObjectMapper mapper;

    public AgentDiscoveryController(AgentProperties properties, AgentBaseUrl baseUrl,
                                    AgentProductFeed productFeed, ObjectMapper mapper) {
        this.properties = properties;
        this.baseUrl = baseUrl;
        this.productFeed = productFeed;
        this.mapper = mapper;
    }

    @GetMapping(value = "/.well-known/acp.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> discovery(HttpServletRequest request) {
        String base = baseUrl.resolve(request);

        ObjectNode root = mapper.createObjectNode();
        root.put("name", "在线购物系统（第二组）");
        root.put("description", "Java 17 + Spring Boot 实现的单卖家在线商城，向平台智能体开放商品发现、购物车、结算下单与商家答疑能力。");

        ObjectNode protocol = mapper.createObjectNode();
        protocol.put("name", "acp");
        ArrayNode versions = protocol.putArray("supported_versions");
        versions.add(properties.getApiVersion());
        protocol.put("api_version_header", "API-Version");
        root.set("protocol", protocol);

        ArrayNode transports = root.putArray("transports");
        transports.add("rest");

        ObjectNode capabilities = mapper.createObjectNode();
        ArrayNode services = capabilities.putArray("services");
        services.add("product_feed");
        services.add("carts");
        services.add("checkout");
        // 商家答疑为阶段 4 的独立能力，单列声明，不影响上面三项的判定
        ArrayNode optional = capabilities.putArray("optional_services");
        optional.add("merchant_chat");
        capabilities.put("auth", "bearer");
        capabilities.put("currency", "CNY");
        capabilities.put("amount_unit", "cent");
        capabilities.put("idempotency_header", "Idempotency-Key");
        root.set("capabilities", capabilities);

        ObjectNode endpoints = mapper.createObjectNode();
        ObjectNode feed = mapper.createObjectNode();
        feed.put("method", "GET");
        feed.put("url", base + "/api/agent/feed");
        endpoints.set("product_feed", feed);
        ObjectNode carts = mapper.createObjectNode();
        carts.put("method", "POST");
        carts.put("url", base + "/carts");
        carts.put("retrieve", base + "/carts/{id}");
        carts.put("update", base + "/carts/{id}");
        carts.put("cancel", base + "/carts/{id}/cancel");
        endpoints.set("carts", carts);
        ObjectNode checkout = mapper.createObjectNode();
        checkout.put("method", "POST");
        checkout.put("url", base + "/checkout_sessions");
        checkout.put("update", base + "/checkout_sessions/{id}");
        checkout.put("retrieve", base + "/checkout_sessions/{id}");
        checkout.put("complete", base + "/checkout_sessions/{id}/complete");
        checkout.put("cancel", base + "/checkout_sessions/{id}/cancel");
        endpoints.set("checkout", checkout);
        ObjectNode chat = mapper.createObjectNode();
        chat.put("method", "POST");
        chat.put("url", base + "/api/agent/chat");
        // 平台可以不传 product_id（整店提问），因此把可选参数在发现文档里显式说明，
        // 避免调用方误以为 context.product_id 必填。
        ObjectNode chatParams = mapper.createObjectNode();
        chatParams.put("session_id", "required");
        chatParams.put("question", "required");
        chatParams.put("context.product_id", "optional");
        chatParams.put("context.history", "optional");
        chat.set("params", chatParams);
        endpoints.set("merchant_chat", chat);
        root.set("endpoints", endpoints);

        // 便于平台自测：给出当前可发现的商品总数（与 feed 同一口径，不含任何敏感信息）
        ObjectNode stats = mapper.createObjectNode();
        stats.put("discoverable_products", productFeed.allDiscoverable().size());
        root.set("stats", stats);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                // 发现文档可能被平台周期性拉取，但不宜缓存过久，避免改配置后长时间不生效
                .cacheControl(CacheControl.maxAge(5, TimeUnit.MINUTES).cachePublic())
                .body(root);
    }
}
