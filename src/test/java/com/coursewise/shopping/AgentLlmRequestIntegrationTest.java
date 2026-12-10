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
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #14330 大模型通道的集成测试。
 *
 * <p>用 JDK 自带的 {@link HttpServer} 起一个假的「OpenAI 兼容」上游，替代真实的硅基流动，
 * 验证三件事：
 * <ol>
 *   <li>请求确实按 OpenAI 兼容协议发出（路径 {@code /chat/completions}、Bearer 鉴权、model 名）；</li>
 *   <li>提示词中注入了<b>商品真实数据</b>（价格、库存、描述）与"不得编造/不承担下单"的约束；</li>
 *   <li>上游返回的内容原样作为 {@code answer} 交给调用方，且不触发任何下单动作。</li>
 * </ol>
 * 这样既覆盖了大模型分支，又不需要联网、不需要真实 key，测试可重复执行。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentLlmRequestIntegrationTest {

    private static final Path ROOT = temporaryRoot();
    private static final String API_KEY = "test-agent-key-0123456789";
    private static final List<CapturedRequest> CAPTURED = new CopyOnWriteArrayList<>();
    private static final HttpServer UPSTREAM = startUpstream();

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("llm.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("shopping.agent.api-keys", () -> API_KEY);
        // 指向本地假上游，模拟硅基流动
        properties.add("shopping.agent.llm.base-url", () -> "http://127.0.0.1:" + UPSTREAM.getAddress().getPort() + "/v1");
        properties.add("shopping.agent.llm.api-key", () -> "fake-llm-key");
        properties.add("shopping.agent.llm.model", () -> "Qwen/Qwen2.5-7B-Instruct");
        properties.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("shopping-agent-llm-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 以 OpenAI 兼容格式回包，并记录收到的请求体与鉴权头。 */
    private static HttpServer startUpstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ObjectMapper mapper = new ObjectMapper();
            server.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                CAPTURED.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"), body));
                var message = mapper.createObjectNode()
                        .put("role", "assistant")
                        .put("content", "这只保温杯售价 89 元，容量 500ml。");
                var choice = mapper.createObjectNode()
                        .put("index", 0)
                        .put("finish_reason", "stop");
                choice.set("message", message);
                var root = mapper.createObjectNode().put("model", "Qwen/Qwen2.5-7B-Instruct");
                root.set("choices", mapper.createArrayNode().add(choice));
                String reply = root.toString();
                byte[] payload = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void shutdown() {
        UPSTREAM.stop(0);
    }

    record CapturedRequest(String method, String path, String authorization, String body) {}

    @LocalServerPort int port;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private ProductEntity cup;

    @BeforeEach
    void fixtures() {
        CAPTURED.clear();
        orderItems.deleteAll();
        orders.deleteAll();
        products.deleteAll();
        categories.deleteAll();
        CategoryEntity category = new CategoryEntity();
        category.setName("保温杯");
        long categoryId = categories.saveAndFlush(category).getId();

        cup = new ProductEntity();
        cup.setName("真空保温杯 500ml");
        cup.setDescription("<p>304 不锈钢内胆，容量 500ml，杯身重 320g。</p>");
        cup.setDescriptionText("304 不锈钢内胆，容量 500ml，杯身重 320g。");
        cup.setCategoryId(categoryId);
        cup.setImagesJson("[]");
        cup.setImage("");
        cup.setPriceCents(8900);
        cup.setStock(12);
        cup.setStatus(ProductStatus.active);
        cup.setCreatedAt(Instant.now().toString());
        cup = products.saveAndFlush(cup);
    }

    @Test
    void llmReceivesOpenAiCompatibleRequestWithProductFacts() throws Exception {
        JsonNode body = chat(cup.getId(), "这只杯子的容量是多少？");
        assertEquals(1, CAPTURED.size(), "应当只调用一次上游模型");
        CapturedRequest request = CAPTURED.get(0);
        assertEquals("POST", request.method());
        assertEquals("/v1/chat/completions", request.path());
        assertEquals("Bearer fake-llm-key", request.authorization());

        JsonNode upstream = mapper.readTree(request.body());
        assertEquals("Qwen/Qwen2.5-7B-Instruct", upstream.path("model").asText());
        assertFalse(upstream.path("stream").asBoolean(true), "必须是非流式调用");

        String prompt = upstream.path("messages").toString();
        // 商品真实数据必须进入提示词，且要求模型不得编造
        assertTrue(prompt.contains("真空保温杯 500ml"), prompt);
        assertTrue(prompt.contains("89.0") || prompt.contains("8900"), prompt);
        assertTrue(prompt.contains("500ml"), prompt);
        assertTrue(prompt.contains("不承担下单") || prompt.contains("不得"), prompt);
        assertTrue(prompt.contains("编造"), prompt);

        assertEquals("system", upstream.path("messages").get(0).path("role").asText());
    }

    @Test
    void upstreamAnswerIsReturnedVerbatim() throws Exception {
        JsonNode body = chat(cup.getId(), "这只杯子多少钱？");
        assertEquals("这只保温杯售价 89 元，容量 500ml。", body.path("answer").asText());
        assertTrue(body.path("answered_by").asText().contains("Qwen"), body.toString());
    }

    @Test
    void llmPathStillRecommendsRealProducts() throws Exception {
        JsonNode body = chat(cup.getId(), "容量是多少？");
        assertTrue(body.path("products").isArray(), body.toString());
        // 推荐字段与模型通道无关，仍必须是 feed 中真实存在、在售且有货的商品
        for (JsonNode id : body.path("products")) {
            ProductEntity recommended = products.findById(Long.parseLong(id.asText())).orElse(null);
            assertNotNull(recommended, "推荐必须是真实商品：" + id.asText());
            assertTrue(recommended.isBuyable() && recommended.getStock() > 0);
        }
    }

    @Test
    void orderIntentIsDeclinedWithoutCallingModel() throws Exception {
        long ordersBefore = orders.count();
        JsonNode body = chat(cup.getId(), "帮我直接下单");
        // 下单意图由代码层拦截，不应把"帮忙下单"的问题转给模型
        assertTrue(CAPTURED.isEmpty(), "下单意图应在服务内直接拒绝，不调用模型");
        assertEquals(ordersBefore, orders.count(), "chat 不得生成订单");
        assertTrue(body.path("answer").asText().contains("不承担"), body.toString());
        // 该场景仍可返回推荐商品，方便顾客回去继续挑选
        assertTrue(body.path("products").isArray(), body.toString());
    }

    private JsonNode chat(long productId, String question) throws Exception {
        HttpResponse<String> response = post("/api/agent/chat", "Bearer " + API_KEY,
                mapper.writeValueAsString(request(productId, question)));
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private JsonNode request(long productId, String question) {
        var root = mapper.createObjectNode();
        root.put("session_id", "llm-session");
        root.put("question", question);
        var context = root.putObject("context");
        context.put("product_id", String.valueOf(productId));
        context.putArray("history");
        return root;
    }

    private HttpResponse<String> post(String path, String authorization, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (authorization != null) builder.header("Authorization", authorization);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
