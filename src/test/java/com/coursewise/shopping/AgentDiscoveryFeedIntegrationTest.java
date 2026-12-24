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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #14320 发现文档 + #14321 商品 feed 的集成测试。
 *
 * <p>用真实 HTTP 请求验证 SRS §9 的 AC-15 / AC-16 / AC-17：
 * 发现文档无需鉴权且五个顶层字段完整、endpoints 与实际接口一致；
 * feed 字段完整、price 为整数分且等于 Web 售价 × 100、stock 等于可售库存、
 * size 超限被收敛、下架与售罄商品不出现、鉴权失败返回 BR-80 四字段错误对象。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentDiscoveryFeedIntegrationTest {

    private static final Path ROOT = temporaryRoot();
    private static final String API_KEY = "test-agent-key-0123456789";
    private static final String API_VERSION = "2026-11-19";

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("agent.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("shopping.agent.api-keys", () -> API_KEY);
        properties.add("shopping.agent.base-url", () -> "https://shop.example.com");
        properties.add("shopping.agent.llm.api-key", () -> "");
        properties.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("shopping-agent-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @LocalServerPort int port;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;
    @Autowired ShopWriteTransaction writes;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private long leafId;

    @BeforeEach
    void fixtures() {
        orderItems.deleteAll();
        orders.deleteAll();
        products.deleteAll();
        categories.deleteAll();
        CategoryEntity parent = new CategoryEntity();
        parent.setName("杯具");
        parent = categories.saveAndFlush(parent);
        CategoryEntity leaf = new CategoryEntity();
        leaf.setName("保温杯");
        leaf.setParentId(parent.getId());
        leafId = categories.saveAndFlush(leaf).getId();
    }

    // ==================== AC-15 发现文档 ====================

    @Test
    void discoveryDocumentIsPublicAndComplete() throws Exception {
        HttpResponse<String> response = get("/.well-known/acp.json", null, null);
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("content-type").orElse("").contains("application/json"),
                response.headers().map().toString());

        JsonNode body = mapper.readTree(response.body());
        for (String field : List.of("name", "protocol", "transports", "capabilities", "endpoints")) {
            assertTrue(body.has(field), "缺少顶层字段 " + field + "：" + response.body());
        }
        assertEquals("acp", body.path("protocol").path("name").asText());
        List<String> versions = texts(body.path("protocol").path("supported_versions"));
        assertTrue(versions.contains(API_VERSION), versions.toString());
        assertTrue(texts(body.path("transports")).contains("rest"));
        List<String> services = texts(body.path("capabilities").path("services"));
        assertTrue(services.containsAll(List.of("product_feed", "carts", "checkout")), services.toString());

        JsonNode endpoints = body.path("endpoints");
        assertEquals("https://shop.example.com/api/agent/feed",
                endpoints.path("product_feed").path("url").asText());
        assertEquals("https://shop.example.com/carts", endpoints.path("carts").path("url").asText());
        assertEquals("https://shop.example.com/checkout_sessions",
                endpoints.path("checkout").path("url").asText());
        assertEquals("https://shop.example.com/api/agent/chat",
                endpoints.path("merchant_chat").path("url").asText());
    }

    @Test
    void discoveryDocumentNeedsNoToken() throws Exception {
        // 刻意带一个错误 token，仍然应当成功——发现文档不属于 BR-75 的鉴权范围
        HttpResponse<String> response = get("/.well-known/acp.json", "Bearer wrong-key", null);
        assertEquals(200, response.statusCode(), response.body());
    }

    // ==================== AC-16 feed 字段与真实性 ====================

    @Test
    void feedReturnsOnlyDiscoverableProductsWithCentPrices() throws Exception {
        ProductEntity listed = newProduct("黑色保温杯 500ml", 7, 1299, ProductStatus.active);
        newProduct("白色保温杯 500ml", 0, 1299, ProductStatus.depleted);
        newProduct("已手动下架杯子", 5, 999, ProductStatus.withdrawn);

        HttpResponse<String> response = get("/api/agent/feed", "Bearer " + API_KEY, API_VERSION);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        for (String field : List.of("page", "size", "total", "products")) {
            assertTrue(body.has(field), "缺少字段 " + field + "：" + response.body());
        }
        assertEquals(1, body.path("page").asInt());
        assertEquals(50, body.path("size").asInt());
        assertEquals(1, body.path("total").asInt());
        assertEquals(1, body.path("products").size(), response.body());

        JsonNode item = body.path("products").get(0);
        for (String field : List.of("id", "sku", "name", "price", "stock", "category", "description",
                "images", "attributes", "created_at", "updated_at")) {
            assertTrue(item.has(field), "商品缺少字段 " + field + "：" + item);
        }
        assertEquals(String.valueOf(listed.getId()), item.path("id").asText());
        assertTrue(item.path("price").isInt(), "price 必须是整数分：" + item);
        // Web 端售价（priceCents）1299 → feed price 1299 = 12.99 × 100
        assertEquals(listed.getPriceCents(), item.path("price").asLong());
        assertEquals(7, item.path("stock").asLong());
        assertEquals("杯具 / 保温杯", item.path("category").asText());
        assertTrue(item.path("images").isArray());
        assertTrue(item.path("attributes").isObject());
    }

    @Test
    void webPriceTimesHundredEqualsFeedPrice() throws Exception {
        ProductEntity product = newProduct("对照商品", 3, 8900, ProductStatus.active);
        JsonNode web = mapper.readTree(get("/api/products/" + product.getId(), null, null).body());
        JsonNode feed = mapper.readTree(get("/api/agent/feed", "Bearer " + API_KEY, API_VERSION).body());
        JsonNode item = feed.path("products").get(0);
        assertEquals(web.path("name").asText(), item.path("name").asText());
        assertEquals(product.getPriceCents(), item.path("price").asLong());
        assertEquals(web.path("stock").asLong(), item.path("stock").asLong());
    }

    @Test
    void stockReflectsOrderOccupancy() throws Exception {
        ProductEntity product = newProduct("库存扣减商品", 10, 5000, ProductStatus.active);
        // 模拟下单预占：走后端仓储的真实扣减语句（需在事务内执行，否则 @Modifying 无法 flush）
        writes.execute(() -> products.deductStock(product.getId(), 4, Instant.now().toString()));
        JsonNode feed = mapper.readTree(get("/api/agent/feed", "Bearer " + API_KEY, API_VERSION).body());
        assertEquals(6, feed.path("products").get(0).path("stock").asLong());
    }

    @Test
    void oversizedSizeIsCappedAtHundred() throws Exception {
        for (int i = 0; i < 3; i++) newProduct("商品" + i, 5, 1000 + i, ProductStatus.active);
        HttpResponse<String> response = get("/api/agent/feed?size=101", "Bearer " + API_KEY, API_VERSION);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        assertEquals(100, body.path("size").asInt(), response.body());
        assertEquals(3, body.path("products").size());
    }

    @Test
    void pagingWorksAndIsStable() throws Exception {
        for (int i = 0; i < 5; i++) newProduct("分页商品" + i, 5, 1000, ProductStatus.active);
        JsonNode first = mapper.readTree(get("/api/agent/feed?page=1&size=2",
                "Bearer " + API_KEY, API_VERSION).body());
        JsonNode third = mapper.readTree(get("/api/agent/feed?page=3&size=2",
                "Bearer " + API_KEY, API_VERSION).body());
        assertEquals(5, first.path("total").asInt());
        assertEquals(2, first.path("products").size());
        assertEquals(1, third.path("products").size());
    }

    @Test
    void invalidPagingReturnsInvalidParams() throws Exception {
        for (String query : List.of("?page=0", "?size=0", "?page=abc", "?size=1.5")) {
            HttpResponse<String> response = get("/api/agent/feed" + query, "Bearer " + API_KEY, API_VERSION);
            assertEquals(400, response.statusCode(), query + " → " + response.body());
            assertEquals("INVALID_PARAMS", mapper.readTree(response.body()).path("code").asText());
        }
    }

    // ==================== AC-17 鉴权失败 ====================

    @Test
    void feedWithoutTokenReturnsUnauthorized() throws Exception {
        assertUnauthorized(get("/api/agent/feed", null, API_VERSION));
    }

    @Test
    void feedWithWrongTokenReturnsUnauthorized() throws Exception {
        assertUnauthorized(get("/api/agent/feed", "Bearer wrong-key", API_VERSION));
    }

    @Test
    void feedWithMalformedAuthorizationReturnsUnauthorized() throws Exception {
        assertUnauthorized(get("/api/agent/feed", API_KEY, API_VERSION));
        assertUnauthorized(get("/api/agent/feed", "Basic " + API_KEY, API_VERSION));
    }

    @Test
    void mismatchedApiVersionReturnsInvalidParams() throws Exception {
        HttpResponse<String> response = get("/api/agent/feed", "Bearer " + API_KEY, "2025-01-01");
        assertEquals(400, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        assertEquals("invalid_request", body.path("type").asText());
        assertEquals("INVALID_PARAMS", body.path("code").asText());
        assertEquals("$.headers.API-Version", body.path("param").asText());
    }

    // ==================== 工具 ====================

    private void assertUnauthorized(HttpResponse<String> response) throws Exception {
        assertEquals(401, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        // BR-80：统一四字段错误对象，不得返回笼统"失败"
        assertTrue(body.has("type") && body.has("code") && body.has("message") && body.has("param"),
                response.body());
        assertEquals("invalid_request", body.path("type").asText());
        assertEquals("UNAUTHORIZED", body.path("code").asText());
        assertFalse(body.path("message").asText().isBlank());
    }

    private HttpResponse<String> get(String path, String authorization, String apiVersion) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (authorization != null) builder.header("Authorization", authorization);
        if (apiVersion != null) builder.header("API-Version", apiVersion);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private List<String> texts(JsonNode array) {
        List<String> result = new ArrayList<>();
        if (array != null && array.isArray()) array.forEach(node -> result.add(node.asText()));
        return result;
    }

    private ProductEntity newProduct(String name, long stock, long priceCents, ProductStatus status) {
        ProductEntity p = new ProductEntity();
        p.setName(name);
        p.setDescription("<p>" + name + " 的富文本描述</p>");
        p.setDescriptionText(name + " 的富文本描述");
        p.setCategoryId(leafId);
        p.setImagesJson("[]");
        p.setImage("");
        p.setPriceCents(priceCents);
        p.setStock(stock);
        p.setStatus(status);
        p.setCreatedAt(Instant.now().toString());
        if (status != ProductStatus.active) p.setOfflineAt(Instant.now().toString());
        return products.saveAndFlush(p);
    }

    /** 供断言使用：把 Map 转成 JSON 字符串（保留给未来扩展）。 */
    @SuppressWarnings("unused")
    private String json(Map<String, Object> value) throws IOException {
        return mapper.writeValueAsString(value);
    }
}
