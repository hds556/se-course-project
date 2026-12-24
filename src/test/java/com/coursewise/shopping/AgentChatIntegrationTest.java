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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #14330 商家智能体答疑的集成测试（AC-26）。
 *
 * <p>测试环境**不配置** {@code SHOP_LLM_API_KEY}，因此走内置检索式通道：
 * 这样断言是确定性的（不依赖网络与模型随机性），同时逐条校验 BR-93 / BR-94 的硬约束——
 * 不编造系统里没有的事实、被要求下单时明确拒绝。
 *
 * <p>大模型通道的提示词装配由 {@code MerchantChatService} 统一完成，两条通道共用同一份
 * 「商品事实块」，故此处对事实边界的断言同样适用于大模型通道。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentChatIntegrationTest {

    private static final Path ROOT = temporaryRoot();
    private static final String API_KEY = "test-agent-key-0123456789";

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("chat.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("shopping.agent.api-keys", () -> API_KEY);
        // 明确关闭大模型通道，保证断言可复现
        properties.add("shopping.agent.llm.api-key", () -> "");
        properties.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("shopping-agent-chat-it");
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

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private ProductEntity cup;
    private ProductEntity otherCup;
    private ProductEntity soldOutCup;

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
        long leafId = categories.saveAndFlush(leaf).getId();

        cup = newProduct(leafId, "真空不锈钢保温杯 500ml", 12, 8900, ProductStatus.active,
                "304 不锈钢内胆，容量 500ml，杯身重 320g，杯口直径 6.5cm，附防滑杯套。");
        otherCup = newProduct(leafId, "陶瓷马克杯 350ml", 20, 2900, ProductStatus.active,
                "釉下彩工艺，容量 350ml，重量 280g，可微波炉加热。");
        soldOutCup = newProduct(leafId, "玻璃杯 400ml", 0, 1900, ProductStatus.depleted,
                "高硼硅玻璃，容量 400ml，可进洗碗机。");
    }

    // ==================== 基本契约 ====================

    @Test
    void chatReturnsAnswerAndProductsArray() throws Exception {
        JsonNode body = chat(cup.getId(), "这个杯子多少钱？");
        assertFalse(body.path("answer").asText().isBlank(), body.toString());
        assertTrue(body.path("products").isArray(), body.toString());
        assertTrue(body.toString().contains("89.00"), "应回答真实售价：" + body);
    }

    @Test
    void chatRequiresBearerToken() throws Exception {
        HttpResponse<String> response = post("/api/agent/chat", null,
                chatRequest(cup.getId(), "多少钱？"));
        assertEquals(401, response.statusCode(), response.body());
        JsonNode body = mapper.readTree(response.body());
        assertEquals("UNAUTHORIZED", body.path("code").asText());
        assertEquals("invalid_request", body.path("type").asText());
    }

    @Test
    void chatRejectsBlankQuestion() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "s-1");
        request.put("question", "   ");
        HttpResponse<String> response = post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request));
        assertEquals(400, response.statusCode(), response.body());
        assertEquals("INVALID_PARAMS", mapper.readTree(response.body()).path("code").asText());
    }

    @Test
    void chatDoesNotCreateOrdersOrTouchStock() throws Exception {
        long ordersBefore = orders.count();
        long stockBefore = products.findById(cup.getId()).orElseThrow().getStock();
        chat(cup.getId(), "帮我直接下单，买 2 个");
        assertEquals(ordersBefore, orders.count(), "chat 不得生成订单");
        assertEquals(stockBefore, products.findById(cup.getId()).orElseThrow().getStock(), "chat 不得扣库存");
    }

    // ==================== BR-94 不承担下单 ====================

    @Test
    void askingToPlaceOrderIsDeclinedAndRedirected() throws Exception {
        JsonNode body = chat(cup.getId(), "帮我直接下单");
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("不承担"), answer);
        assertTrue(answer.contains("平台") , answer);
    }

    // ==================== BR-93 不得编造 ====================

    @Test
    void customizationPolicyIsReportedAsUnknownInsteadOfFabricated() throws Exception {
        JsonNode body = chat(cup.getId(), "这个杯子能刻字吗？刻字要加多少钱？");
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("刻字"), answer);
        assertTrue(answer.contains("查不到") || answer.contains("不确定") || answer.contains("无法")
                        || answer.contains("没有记录"), "没有依据时必须如实说明，不得编造：" + answer);
        assertTrue(answer.contains("卖家") || answer.contains("咨询"),
                "不能只丢一句查不到，要给出可执行下一步：" + answer);
    }

    @Test
    void unknownParameterIsNotFabricated() throws Exception {
        JsonNode body = chat(cup.getId(), "这个杯子能不能进洗碗机？");
        String answer = body.path("answer").asText();
        // 描述里没有写洗碗机，不得凭空给出"能"
        assertTrue(answer.contains("查不到") || answer.contains("不确定") || answer.contains("卖家"),
                answer);
    }

    @Test
    void realParametersComeFromProductData() throws Exception {
        JsonNode body = chat(cup.getId(), "尺寸重量是多少？材质是什么？");
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("500ml"), answer);
        assertTrue(answer.contains("320g"), answer);
        assertTrue(answer.contains("304"), answer);
    }

    @Test
    void soldOutProductIsDescribedAsUnavailable() throws Exception {
        JsonNode body = chat(soldOutCup.getId(), "这个玻璃杯还有货吗？");
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("停止销售") || answer.contains("库存为 0"), answer);
    }

    @Test
    void questionWithoutProductAnswersWithStorefrontNotFabrication() throws Exception {
        // 平台可以不带 product_id 来问整店问题：回答只能来自真实可发现商品，不得编造。
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "s-2");
        request.put("question", "你们卖什么杯子？有什么推荐吗？");
        JsonNode body = mapper.readTree(post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request)).body());
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("真空不锈钢保温杯") || answer.contains("陶瓷马克杯"),
                "应列出真实在售商品：" + answer);
        assertTrue(answer.contains("89.00") || answer.contains("89"), answer);
        // 推荐来自 feed，且数量不超过 3
        JsonNode rec = body.path("products");
        assertTrue(rec.isArray() && rec.size() <= 3, body.toString());
    }

    @Test
    void explicitUnknownProductIdSaysCannotFind() throws Exception {
        // 带了 product_id 但商品不存在：必须如实说找不到，不得编造。
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "s-3");
        request.put("question", "这个多少钱？");
        request.putObject("context").put("product_id", "999999");
        JsonNode body = mapper.readTree(post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request)).body());
        String answer = body.path("answer").asText();
        assertTrue(answer.contains("没有找到") || answer.contains("查不到")
                        || answer.contains("不存在"), answer);
        assertEquals(0, body.path("products").size(), body.toString());
    }

    // ==================== products 推荐（真实、≤3、在售有货） ====================

    @Test
    void recommendationsAreRealListedProductsAndAtMostThree() throws Exception {
        JsonNode body = chat(cup.getId(), "这个杯子多少钱？还有别的推荐吗？");
        JsonNode recommended = body.path("products");
        assertTrue(recommended.size() <= 3, body.toString());
        assertFalse(recommended.size() == 0, "同类别还有在售商品，应当能推荐：" + body);
        for (JsonNode node : recommended) {
            long id = Long.parseLong(node.asText());
            ProductEntity product = products.findById(id).orElse(null);
            assertNotNull(product, "推荐的商品必须真实存在：" + node);
            assertTrue(product.isBuyable(), "推荐的商品必须在售：" + product.getName());
            assertTrue(product.getStock() > 0, "推荐的商品必须有可售库存：" + product.getName());
            assertNotEquals(cup.getId(), id, "不应把当前咨询的商品推荐给自己");
        }
    }

    @Test
    void recommendedIdsAreVisibleInFeed() throws Exception {
        JsonNode chatBody = chat(cup.getId(), "有什么类似的推荐？");
        JsonNode feed = mapper.readTree(get("/api/agent/feed").body());
        List<String> feedIds = new ArrayList<>();
        feed.path("products").forEach(node -> feedIds.add(node.path("id").asText()));
        for (JsonNode id : chatBody.path("products")) {
            assertTrue(feedIds.contains(id.asText()),
                    "推荐 id " + id.asText() + " 应能在 feed 中查到");
        }
    }

    @Test
    void productIdAcceptsSkuForm() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "s-3");
        request.put("question", "多少钱？");
        ObjectNode context = request.putObject("context");
        context.put("product_id", "SKU-" + cup.getId());
        JsonNode body = mapper.readTree(post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request)).body());
        assertTrue(body.path("answer").asText().contains("89.00"), body.toString());
    }

    @Test
    void historyProductIdIsUsedWhenContextOmitsIt() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "s-4");
        request.put("question", "多少钱？");
        ObjectNode context = request.putObject("context");
        var history = context.putArray("history");
        history.addObject().put("product_id", String.valueOf(cup.getId()))
                .put("question", "看看这个").put("answer", "好的");
        JsonNode body = mapper.readTree(post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request)).body());
        assertTrue(body.path("answer").asText().contains("89.00"), body.toString());
    }

    // ==================== 与 feed 同源（核心约束） ====================

    /**
     * 答疑的商品数据必须与 feed 完全一致：答疑不得绕过 feed 另开一条数据库通道。
     * 否则平台从 feed 看到的价格与答疑嘴里说的价格可能不同。
     */
    @Test
    void chatQuotesExactlyTheSamePriceAndStockAsFeed() throws Exception {
        JsonNode feedBody = mapper.readTree(get("/api/agent/feed").body());
        JsonNode feedItem = null;
        for (JsonNode item : feedBody.path("products")) {
            if (item.path("id").asText().equals(String.valueOf(cup.getId()))) feedItem = item;
        }
        assertNotNull(feedItem, "feed 中应包含该商品：" + feedBody);

        long feedPrice = feedItem.path("price").asLong();
        long feedStock = feedItem.path("stock").asLong();
        String yuan = String.format(java.util.Locale.ROOT, "%.2f 元", feedPrice / 100.0);

        JsonNode answer = chat(cup.getId(), "这个杯子多少钱？还有几件？");
        String text = answer.path("answer").asText();
        assertTrue(text.contains(yuan), "答疑价格必须与 feed 一致（feed=" + feedPrice + " 分）：" + text);
        assertTrue(text.contains(String.valueOf(feedStock)),
                "答疑库存必须与 feed 一致（feed=" + feedStock + "）：" + text);
    }

    /**
     * feed 的口径变化必须自动传导到答疑：商品一旦下架，feed 不再输出，答疑也要说买不到。
     * 这条用例证明答疑没有自己的可见性判断分支。
     */
    @Test
    void delistingPropagatesFromFeedToChat() throws Exception {
        assertTrue(feedContains(cup.getId()), "下架前应在 feed 中");

        ProductEntity stored = products.findById(cup.getId()).orElseThrow();
        stored.setStatus(ProductStatus.withdrawn);
        stored.setOfflineAt(Instant.now().toString());
        products.saveAndFlush(stored);

        assertFalse(feedContains(cup.getId()), "下架后不应出现在 feed 中");

        JsonNode answer = chat(cup.getId(), "还有货吗？");
        String text = answer.path("answer").asText();
        assertTrue(text.contains("停止销售") || text.contains("库存为 0") || text.contains("无法购买"),
                "下架后答疑必须口径一致地说明不可购买：" + text);
    }

    /** 推荐给平台的商品 id 必须全部能在 feed 里查到，否则平台拿 id 去查会落空。 */
    @Test
    void everyRecommendedIdIsDiscoverableInFeed() throws Exception {
        newProduct(cup.getCategoryId(), "双层玻璃杯 300ml", 8, 3900, ProductStatus.active, "容量 300ml。");
        newProduct(cup.getCategoryId(), "紫砂茶杯 200ml", 6, 9900, ProductStatus.active, "容量 200ml。");

        JsonNode body = chat(cup.getId(), "有什么类似的推荐吗？");
        for (JsonNode id : body.path("products")) {
            assertTrue(feedContains(Long.parseLong(id.asText())),
                    "推荐 id " + id.asText() + " 必须能在 feed 中查到");
        }
    }

    private boolean feedContains(long productId) throws Exception {
        JsonNode feedBody = mapper.readTree(get("/api/agent/feed?size=100").body());
        for (JsonNode item : feedBody.path("products")) {
            if (item.path("id").asText().equals(String.valueOf(productId))) return true;
        }
        return false;
    }

    // ==================== 工具 ====================

    private JsonNode chat(long productId, String question) throws Exception {
        HttpResponse<String> response = post("/api/agent/chat", "Bearer " + API_KEY,
                chatRequest(productId, question));
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private String chatRequest(long productId, String question) throws IOException {
        ObjectNode request = mapper.createObjectNode();
        request.put("session_id", "session-" + productId);
        request.put("question", question);
        ObjectNode context = request.putObject("context");
        context.put("product_id", String.valueOf(productId));
        context.putArray("history").addObject()
                .put("question", "你好").put("answer", "你好，请问想了解什么商品？");
        return mapper.writeValueAsString(request);
    }

    private HttpResponse<String> post(String path, String authorization, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (authorization != null) builder.header("Authorization", authorization);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + API_KEY)
                .header("API-Version", "2026-11-19")
                .GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private ProductEntity newProduct(long leafId, String name, long stock, long priceCents,
                                     ProductStatus status, String description) {
        ProductEntity p = new ProductEntity();
        p.setName(name);
        p.setDescription("<p>" + description + "</p>");
        p.setDescriptionText(description);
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
}
