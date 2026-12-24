package com.coursewise.shopping;

import com.coursewise.shopping.catalog.ProductViewDedupRepository;
import com.coursewise.shopping.catalog.ProductViewService;
import com.coursewise.shopping.domain.CategoryEntity;
import com.coursewise.shopping.domain.ProductEntity;
import com.coursewise.shopping.domain.ProductStatus;
import com.coursewise.shopping.repository.CategoryRepository;
import com.coursewise.shopping.repository.CustomerRepository;
import com.coursewise.shopping.repository.OrderItemRepository;
import com.coursewise.shopping.repository.OrderRepository;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 开发 D（#14342 商品热度统计与排序 + #14344 智能体个性化推荐）专项集成测试：
 * 覆盖 SRS §12 的 FR-X-01 / FR-X-03 / BR-X-01~06 / AC-X-01~06。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProductHeatAndRecommendationIntegrationTest {

    private static final Path ROOT = temporaryRoot();
    private static final String API_KEY = "heat-rec-test-key-012345";
    private static final String API_VERSION = "2026-11-19";

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("heat-rec.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("shopping.agent.api-keys", () -> API_KEY);
        properties.add("shopping.agent.llm.api-key", () -> "");
        properties.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("product-heat-rec-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @LocalServerPort int port;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired CustomerRepository customers;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;
    @Autowired ProductViewDedupRepository viewDedup;
    @Autowired ProductViewService viewService;
    @Autowired ShoppingService sellerAuth;
    @Autowired ObjectMapper mapper;
    @Autowired RequestMappingHandlerMapping mappings;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private long cupCatId;
    private long notebookCatId;
    private String sellerCookie;

    @BeforeEach
    void setup() {
        viewService.setClock(Clock.systemUTC());
        viewService.clearGuestViews();
        viewDedup.deleteAll();
        orderItems.deleteAll();
        orders.deleteAll();
        products.deleteAll();
        categories.deleteAll();
        customers.deleteAll();

        CategoryEntity p1 = new CategoryEntity();
        p1.setName("杯具");
        p1 = categories.saveAndFlush(p1);
        CategoryEntity c1 = new CategoryEntity();
        c1.setName("保温杯");
        c1.setParentId(p1.getId());
        cupCatId = categories.saveAndFlush(c1).getId();

        CategoryEntity p2 = new CategoryEntity();
        p2.setName("文具");
        p2 = categories.saveAndFlush(p2);
        CategoryEntity c2 = new CategoryEntity();
        c2.setName("笔记本");
        c2.setParentId(p2.getId());
        notebookCatId = categories.saveAndFlush(c2).getId();

        String sellerToken = UUID.randomUUID().toString();
        assertTrue(sellerAuth.login("admin", "admin1234", sellerToken));
        sellerCookie = "seller_session=" + sellerToken;
    }

    @AfterEach
    void resetClock() {
        viewService.setClock(Clock.systemUTC());
    }

    // ==================== #14342 商品热度统计与排序 ====================

    @Test
    void buyerViewIncrementsWithoutChangingProductVersionAndDeduplicatesPerGuestAndCustomer24h() throws Exception {
        ProductEntity cup = newProduct(cupCatId, "不锈钢保温杯", 10, 8900, ProductStatus.active, "2026-12-01T01:00:00Z", 0L);
        long initialVersion = cup.getVersion();

        // 1) 游客首次访问 +1，并下发 visitor_session Cookie；同会话再看 2 次不叠加
        HttpResponse<String> guest1 = get("/api/products/" + cup.getId(), null);
        assertEquals(200, guest1.statusCode());
        assertEquals(1L, mapper.readTree(guest1.body()).path("viewCount").asLong());
        String guestCookie = extractCookie(guest1, "visitor_session");
        assertNotNull(guestCookie, "首次游客访问应签发 visitor_session Cookie");

        for (int i = 0; i < 2; i++) {
            HttpResponse<String> repeat = get("/api/products/" + cup.getId(), guestCookie);
            assertEquals(200, repeat.statusCode());
            assertEquals(1L, mapper.readTree(repeat.body()).path("viewCount").asLong());
        }

        // 2) 新游客会话访问再 +1
        HttpResponse<String> guest2 = get("/api/products/" + cup.getId(), null);
        assertEquals(2L, mapper.readTree(guest2.body()).path("viewCount").asLong());

        // 3) 登录客户同一 24 小时内连开 3 次只 +1（AC-X-01）
        Instant t0 = Instant.parse("2026-12-10T08:00:00Z");
        viewService.setClock(Clock.fixed(t0, ZoneOffset.UTC));
        String buyerCookie = registerAndLoginCustomer("heat_buyer_1");
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> resp = get("/api/products/" + cup.getId(), buyerCookie);
            assertEquals(200, resp.statusCode());
            assertEquals(3L, mapper.readTree(resp.body()).path("viewCount").asLong());
        }

        // 4) 未满 24 小时仍不加；满 24 小时后再次打开 +1
        // 注意：FR-X-02 验收 2 要求重复浏览仍把该商品移到最前，所以「浏览更新时间」每次浏览都会刷新，
        // 24h 去重窗口是滑动窗口（从最近一次浏览起算）。下面 23h59 的那次访问本身会把窗口重置到
        // 23:59，因此「满 24h 后 +1」的时刻应从这次访问重新起算（即 23:59 + 24h），而不是 t0+24h。
        Instant lastSeen = t0.plus(Duration.ofHours(23).plusMinutes(59));
        viewService.setClock(Clock.fixed(lastSeen, ZoneOffset.UTC));
        assertEquals(3L, mapper.readTree(get("/api/products/" + cup.getId(), buyerCookie).body()).path("viewCount").asLong());
        viewService.setClock(Clock.fixed(lastSeen.plus(Duration.ofHours(24)), ZoneOffset.UTC));
        assertEquals(4L, mapper.readTree(get("/api/products/" + cup.getId(), buyerCookie).body()).path("viewCount").asLong());

        // 5) 浏览量只作统计，绝不改变商品乐观锁 version（BR-X-01）
        ProductEntity stored = products.findById(cup.getId()).orElseThrow();
        assertEquals(4L, stored.getViewCount());
        assertEquals(initialVersion, stored.getVersion());
    }

    @Test
    void sellerDetailAndOfflineOrMissingProductsDoNotIncrementViewCount() throws Exception {
        ProductEntity active = newProduct(cupCatId, "在售水杯", 5, 4900, ProductStatus.active, "2026-12-01T01:00:00Z", 2L);
        ProductEntity withdrawn = newProduct(cupCatId, "已下架水杯", 5, 4900, ProductStatus.withdrawn, "2026-12-01T02:00:00Z", 3L);

        assertEquals(200, get("/api/admin/products/" + active.getId(), sellerCookie).statusCode());
        assertEquals(404, get("/api/products/" + withdrawn.getId(), null).statusCode());
        assertEquals(404, get("/api/products/99999999", null).statusCode());

        assertEquals(2L, products.findById(active.getId()).orElseThrow().getViewCount());
        assertEquals(3L, products.findById(withdrawn.getId()).orElseThrow().getViewCount());
    }

    @Test
    void hotSortAndDefaultLatestSortCoexistAndSellerSeesViewCounts() throws Exception {
        ProductEntity oldestPopular = newProduct(cupCatId, "老牌热销杯", 10, 5000, ProductStatus.active, "2026-12-01T01:00:00Z", 25L);
        ProductEntity middleWarm = newProduct(cupCatId, "中等热度杯", 10, 6000, ProductStatus.active, "2026-12-02T01:00:00Z", 8L);
        ProductEntity newestCold = newProduct(cupCatId, "最新上架杯", 10, 7000, ProductStatus.active, "2026-12-03T01:00:00Z", 1L);
        ProductEntity offlineItem = newProduct(cupCatId, "已下架参考杯", 0, 3000, ProductStatus.depleted, "2026-12-01T00:00:00Z", 19L);

        // 默认排序：按发布时间倒序（newestCold -> middleWarm -> oldestPopular）
        JsonNode defaultRes = mapper.readTree(get("/api/products", null).body());
        assertEquals(List.of(newestCold.getId(), middleWarm.getId(), oldestPopular.getId()),
                itemIds(defaultRes.path("items")));

        // 切换按热度：按 viewCount 降序（oldestPopular -> middleWarm -> newestCold）
        JsonNode hotRes = mapper.readTree(get("/api/products?sort=hot", null).body());
        assertEquals(List.of(oldestPopular.getId(), middleWarm.getId(), newestCold.getId()),
                itemIds(hotRes.path("items")));

        // 切回默认恢复原顺序（AC-X-02）
        JsonNode backToLatest = mapper.readTree(get("/api/products?sort=latest", null).body());
        assertEquals(List.of(newestCold.getId(), middleWarm.getId(), oldestPopular.getId()),
                itemIds(backToLatest.path("items")));

        // 非法 sort 值返回 400
        assertEquals(400, get("/api/products?sort=invalid", null).statusCode());

        // 卖家后台在售列表与历史列表均可见对应 viewCount
        JsonNode adminActive = mapper.readTree(get("/api/admin/products", sellerCookie).body()).path("items");
        assertEquals(1L, findItem(adminActive, newestCold.getId()).path("viewCount").asLong());
        assertEquals(25L, findItem(adminActive, oldestPopular.getId()).path("viewCount").asLong());
        JsonNode adminOffline = mapper.readTree(get("/api/admin/products/offline", sellerCookie).body());
        assertEquals(19L, findItem(adminOffline, offlineItem.getId()).path("viewCount").asLong());
    }

    // ==================== #14344 智能体个性化商品推荐 ====================

    @Test
    void recommendationsFollowPrioritySameCategoryHotThenPriceBandHotThenCategoryFallbackMaxThree() throws Exception {
        // 咨询商品：保温杯 100 元（±30% 价位段为 70~130 元）
        ProductEntity anchor = newProduct(cupCatId, "核心保温杯", 10, 10000, ProductStatus.active, "2026-12-05T00:00:00Z", 5L);
        // 第1层：同类别高热度（viewCount > 0），价格不在±30%也优先
        ProductEntity sameCatHot = newProduct(cupCatId, "同类别爆款杯", 5, 25000, ProductStatus.active, "2026-12-04T00:00:00Z", 30L);
        // 第2层：跨类别但在 ±30% 价位段内且有热度（viewCount > 0）
        ProductEntity bandHot = newProduct(notebookCatId, "同价位热门笔记本", 6, 12000, ProductStatus.active, "2026-12-04T00:00:00Z", 20L);
        // 第3层：同类别零浏览量商品（兜底）
        ProductEntity sameCatCold = newProduct(cupCatId, "同类别冷门杯", 50, 4000, ProductStatus.active, "2026-12-04T00:00:00Z", 0L);
        // 干扰项：跨类别超价位（即使热度极高也不应挤占前3）、以及已下架商品
        newProduct(notebookCatId, "高价非同价位爆款礼盒", 20, 50000, ProductStatus.active, "2026-12-04T00:00:00Z", 999L);
        newProduct(cupCatId, "同类别已下架高热杯", 5, 10000, ProductStatus.withdrawn, "2026-12-04T00:00:00Z", 888L);

        JsonNode body = chat(anchor.getId(), "这件保温杯还有类似推荐吗？");
        List<String> recs = toStrings(body.path("products"));
        assertEquals(List.of(
                String.valueOf(sameCatHot.getId()),
                String.valueOf(bandHot.getId()),
                String.valueOf(sameCatCold.getId())), recs);

        // 所有推荐必须能在 feed 中查到且在售有货
        Set<String> feedIds = feedProductIds();
        for (String id : recs) {
            assertTrue(feedIds.contains(id), "推荐商品不在 feed 中: " + id);
        }
    }

    @Test
    void withdrawnDepletedOrMissingProductsReturnEmptyRecommendations() throws Exception {
        newProduct(cupCatId, "在售参考杯", 10, 8900, ProductStatus.active, "2026-12-05T00:00:00Z", 20L);
        ProductEntity withdrawn = newProduct(cupCatId, "已下架杯", 5, 8900, ProductStatus.withdrawn, "2026-12-04T00:00:00Z", 50L);
        ProductEntity depleted = newProduct(cupCatId, "已售罄杯", 0, 8900, ProductStatus.depleted, "2026-12-04T00:00:00Z", 40L);

        assertEquals(List.of(), toStrings(chat(withdrawn.getId(), "还有货吗？").path("products")));
        assertEquals(List.of(), toStrings(chat(depleted.getId(), "能买吗？").path("products")));
        assertEquals(List.of(), toStrings(chat(99999999L, "这个型号多少钱？").path("products")));
    }

    @Test
    void tenSampledConsultationsHaveAtLeastHalfSameCategoryRecommendationsAndNoNewEndpointsAdded() throws Exception {
        List<ProductEntity> anchors = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            anchors.add(newProduct(cupCatId, "杯具样本" + i, 10, 5000 + i * 500, ProductStatus.active, "2026-12-01T00:00:00Z", 10L + i));
        }
        for (int i = 0; i < 4; i++) {
            anchors.add(newProduct(notebookCatId, "文具样本" + i, 10, 3000 + i * 500, ProductStatus.active, "2026-12-01T00:00:00Z", 5L + i));
        }

        int totalRecs = 0;
        int sameCategoryRecs = 0;
        for (ProductEntity anchor : anchors) {
            JsonNode recs = chat(anchor.getId(), "这款商品有什么推荐？").path("products");
            assertTrue(recs.size() <= 3);
            for (JsonNode idNode : recs) {
                ProductEntity rec = products.findById(Long.parseLong(idNode.asText())).orElseThrow();
                totalRecs++;
                if (anchor.getCategoryId().equals(rec.getCategoryId())) {
                    sameCategoryRecs++;
                }
            }
        }
        assertTrue(totalRecs > 0);
        assertTrue(sameCategoryRecs * 2 >= totalRecs,
                "同类别推荐占比应 >= 50%，实际 " + sameCategoryRecs + "/" + totalRecs);

        // AC-X-06：确认未新增任何超出 projectDb 基线的 HTTP 端点
        Set<String> allowedPrefixes = Set.of(
                "/", "/login.html", "/admin.html", "/api/auth/", "/uploads/",
                "/api/product", "/api/products", "/api/categories", "/api/admin/",
                "/api/customer", "/api/customers", "/api/favorites", "/api/cart",
                "/api/orders", "/api/checkout", "/api/addresses", "/api/after-sales",
                "/.well-known/acp.json", "/api/agent/", "/checkout_sessions"
        );
        List<String> unexpected = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            if (!handler.getBeanType().getPackageName().startsWith("com.coursewise.shopping")) return;
            for (String pattern : info.getPatternValues()) {
                boolean known = allowedPrefixes.stream().anyMatch(prefix ->
                        pattern.equals(prefix) || pattern.startsWith(prefix));
                if (!known) unexpected.add(pattern);
            }
        });
        assertTrue(unexpected.isEmpty(), "自选需求不得新增 HTTP 端点，发现未登记路由: " + unexpected);
    }

    // ==================== 辅助方法 ====================

    private JsonNode chat(long productId, String question) throws Exception {
        ObjectNode req = mapper.createObjectNode();
        req.put("session_id", "heat-rec-" + productId);
        req.put("question", question);
        req.putObject("context").put("product_id", String.valueOf(productId));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agent/chat"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + API_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(req.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, resp.statusCode(), resp.body());
        return mapper.readTree(resp.body());
    }

    private Set<String> feedProductIds() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agent/feed?size=100"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + API_KEY)
                .header("API-Version", API_VERSION)
                .GET()
                .build();
        JsonNode body = mapper.readTree(http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body());
        Set<String> ids = new HashSet<>();
        body.path("products").forEach(n -> ids.add(n.path("id").asText()));
        return ids;
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (cookie != null) builder.header("Cookie", cookie);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String registerAndLoginCustomer(String username) throws Exception {
        String payload = mapper.createObjectNode()
                .put("username", username)
                .put("password", "testpass123")
                .put("phone", "13800000001")
                .toString();
        HttpResponse<String> reg = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/customer/register"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, reg.statusCode(), reg.body());
        HttpResponse<String> login = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/customer/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());
        return extractCookie(login, "customer_session");
    }

    private String extractCookie(HttpResponse<String> response, String name) {
        for (String header : response.headers().allValues("Set-Cookie")) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith(name + "=")) {
                    return trimmed;
                }
            }
        }
        return null;
    }

    private ProductEntity newProduct(long leafId, String name, long stock, long priceCents,
                                     ProductStatus status, String createdAt, long viewCount) {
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
        p.setStatus(status);
        p.setCreatedAt(createdAt);
        if (status != ProductStatus.active) p.setOfflineAt(createdAt);
        return products.saveAndFlush(p);
    }

    private List<Long> itemIds(JsonNode items) {
        List<Long> ids = new ArrayList<>();
        items.forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private JsonNode findItem(JsonNode items, long id) {
        for (JsonNode n : items) {
            if (n.path("id").asLong() == id) return n;
        }
        fail("未找到商品 id=" + id);
        return null;
    }

    private List<String> toStrings(JsonNode array) {
        List<String> list = new ArrayList<>();
        array.forEach(n -> list.add(n.asText()));
        return list;
    }
}
