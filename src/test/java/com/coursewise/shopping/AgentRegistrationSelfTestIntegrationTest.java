package com.coursewise.shopping;

import com.coursewise.shopping.domain.CategoryEntity;
import com.coursewise.shopping.domain.ProductEntity;
import com.coursewise.shopping.domain.ProductStatus;
import com.coursewise.shopping.repository.CategoryRepository;
import com.coursewise.shopping.repository.OrderItemRepository;
import com.coursewise.shopping.repository.OrderRepository;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #14331 平台商家接入登记与分阶段自测集成验证：
 * 验证发现文档与实际接口一致、Bearer 鉴权、阶段 1（发现+Feed）→ 阶段 3（结算下单）→ 阶段 4（答疑推荐）
 * 全流程自测闭环通过，以及仓库配置文件中不含明文密钥。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentRegistrationSelfTestIntegrationTest {

    private static final Path ROOT = temporaryRoot();
    private static final String API_KEY = "self-test-integration-key-987654";
    private static final String API_VERSION = "2026-11-19";

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("reg.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("shopping.agent.api-keys", () -> API_KEY);
        properties.add("shopping.agent.base-url", () -> "");
        properties.add("shopping.agent.llm.api-key", () -> "");
        properties.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("agent-registration-self-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @LocalServerPort int port;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private ProductEntity first;
    private ProductEntity second;

    @BeforeEach
    void fixtures() {
        orderItems.deleteAll();
        orders.deleteAll();
        products.deleteAll();
        categories.deleteAll();
        CategoryEntity parent = new CategoryEntity();
        parent.setName("办公用品");
        parent = categories.saveAndFlush(parent);
        CategoryEntity leaf = new CategoryEntity();
        leaf.setName("笔记本");
        leaf.setParentId(parent.getId());
        long leafId = categories.saveAndFlush(leaf).getId();

        first = newProduct(leafId, "牛皮纸笔记本 A5", 10, 2500, 8L);
        second = newProduct(leafId, "网格笔记本 B5", 10, 2900, 15L);
    }

    @Test
    void stagedSelfTestPassesDiscoveryFeedCheckoutAndChatWithRecommendations() throws Exception {
        // Stage 1: 发现文档免鉴权，endpoints 与当前服务地址一致
        HttpResponse<String> discResp = send("GET", "/.well-known/acp.json", null, null, null);
        assertEquals(200, discResp.statusCode());
        JsonNode disc = mapper.readTree(discResp.body());
        String feedUrl = disc.path("endpoints").path("product_feed").path("url").asText();
        String checkoutUrl = disc.path("endpoints").path("checkout").path("url").asText();
        String chatUrl = disc.path("endpoints").path("merchant_chat").path("url").asText();
        assertTrue(feedUrl.endsWith("/api/agent/feed"));
        assertTrue(checkoutUrl.endsWith("/checkout_sessions"));
        assertTrue(chatUrl.endsWith("/api/agent/chat"));

        // Stage 1: Feed 未鉴权 401，携带合法 Bearer 与版本头 200
        assertEquals(401, send("GET", "/api/agent/feed", null, API_VERSION, null).statusCode());
        HttpResponse<String> feedResp = send("GET", "/api/agent/feed", "Bearer " + API_KEY, API_VERSION, null);
        assertEquals(200, feedResp.statusCode(), feedResp.body());
        JsonNode feed = mapper.readTree(feedResp.body());
        assertEquals(2, feed.path("products").size());

        // Stage 4: 商家答疑 + 热度推荐命中同类别高热度商品 second
        ObjectNode chatReq = mapper.createObjectNode();
        chatReq.put("session_id", "reg-chat-1");
        chatReq.put("question", "这本笔记本多少钱？还有别的推荐吗？");
        chatReq.putObject("context").put("product_id", String.valueOf(first.getId()));
        HttpResponse<String> chatResp = send("POST", "/api/agent/chat", "Bearer " + API_KEY, null, chatReq.toString());
        assertEquals(200, chatResp.statusCode(), chatResp.body());
        JsonNode chatBody = mapper.readTree(chatResp.body());
        assertTrue(chatBody.path("answer").asText().contains("25.00"));
        assertEquals(List.of(String.valueOf(second.getId())),
                List.of(chatBody.path("products").get(0).asText()));

        // Stage 3: 创建结算会话 → 幂等重放 → 更新 → 完成下单 → 重复 complete 返回 409
        String idemKey = UUID.randomUUID().toString();
        ObjectNode createSession = mapper.createObjectNode();
        createSession.putObject("buyer").put("id", "b-1").put("name", "自测用户").put("email", "reg-self@example.com")
                .put("phone", "13800000000");
        createSession.putArray("line_items").addObject().put("id", String.valueOf(first.getId())).put("quantity", 2);
        createSession.put("currency", "CNY");

        HttpResponse<String> cs1 = sendWithIdem("POST", "/checkout_sessions", idemKey, createSession.toString());
        assertEquals(201, cs1.statusCode(), cs1.body());
        String sid = mapper.readTree(cs1.body()).path("id").asText();

        HttpResponse<String> csReplay = sendWithIdem("POST", "/checkout_sessions", idemKey, createSession.toString());
        assertEquals(201, csReplay.statusCode());
        assertEquals("true", csReplay.headers().firstValue("Idempotent-Replayed").orElse(""));

        HttpResponse<String> complete = sendWithIdem("POST", "/checkout_sessions/" + sid + "/complete",
                UUID.randomUUID().toString(), "{}");
        assertEquals(200, complete.statusCode(), complete.body());
        JsonNode done = mapper.readTree(complete.body());
        assertEquals("completed", done.path("status").asText());
        assertTrue(done.path("order").path("id").asLong() > 0);
        assertEquals(8L, products.findById(first.getId()).orElseThrow().getStock());

        HttpResponse<String> dupComplete = sendWithIdem("POST", "/checkout_sessions/" + sid + "/complete",
                UUID.randomUUID().toString(), "{}");
        assertEquals(409, dupComplete.statusCode(), dupComplete.body());
        assertEquals("ORDER_ALREADY_EXISTS", mapper.readTree(dupComplete.body()).path("code").asText());
    }

    @Test
    void repositoryConfigFilesContainNoPlaintextKeys() throws IOException {
        for (String rel : List.of(
                "src/main/resources/application.properties",
                "src/main/resources/application-local.properties.example",
                "deploy/docker-compose.yml",
                "deploy/.env.example")) {
            Path p = Path.of(rel);
            assertTrue(Files.exists(p), "配置文件缺失: " + rel);
            String content = Files.readString(p, StandardCharsets.UTF_8);
            assertFalse(content.contains("sk-"), "配置中不得出现明文模型密钥: " + rel);
        }
    }

    private HttpResponse<String> send(String method, String path, String auth, String apiVersion, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (auth != null) builder.header("Authorization", auth);
        if (apiVersion != null) builder.header("API-Version", apiVersion);
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> sendWithIdem(String method, String path, String idemKey, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + API_KEY)
                .header("API-Version", API_VERSION)
                .header("Idempotency-Key", idemKey)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private ProductEntity newProduct(long leafId, String name, long stock, long priceCents, long viewCount) {
        ProductEntity p = new ProductEntity();
        p.setName(name);
        p.setDescription("<p>" + name + "</p>");
        p.setDescriptionText(name);
        p.setCategoryId(leafId);
        p.setImagesJson("[]");
        p.setImage("");
        p.setPriceCents(priceCents);
        p.setStock(stock);
        p.setViewCount(viewCount);
        p.setStatus(ProductStatus.active);
        p.setCreatedAt(Instant.now().toString());
        return products.saveAndFlush(p);
    }
}
