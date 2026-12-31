package com.coursewise.shopping;

import com.coursewise.shopping.agent.*;
import com.coursewise.shopping.customer.CustomerService;
import com.coursewise.shopping.domain.*;
import com.coursewise.shopping.order.OrderService;
import com.coursewise.shopping.repository.*;
import com.coursewise.shopping.seller.SellerOrderService;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** B 的四项需求：真实 HTTP、SQLite 事务、并发、原订单后续流转与客户认领。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentCheckoutIntegrationTest {
    private static final Path ROOT = temporaryRoot();
    private static final String KEY = "checkout-test-key";
    private static final String VERSION = "2026-11-19";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("checkout.db"));
        p.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        p.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        p.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        p.add("shopping.agent.api-keys", () -> KEY + ",second-checkout-key");
        p.add("shopping.agent.base-url", () -> "https://shop.example.com");
        p.add("shopping.agent.llm.api-key", () -> "");
        p.add("logging.level.root", () -> "WARN");
    }

    private static Path temporaryRoot() {
        try { return Files.createTempDirectory("shopping-checkout-it"); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired ProductRepository products;
    @Autowired OrderRepository orders;
    @MockitoSpyBean OrderItemRepository orderItems;
    @Autowired CustomerRepository customers;
    @Autowired AddressRepository addresses;
    @Autowired CheckoutSessionRepository sessions;
    @Autowired CheckoutReplayRepository replays;
    @Autowired CustomerService customerService;
    @Autowired OrderService orderService;
    @Autowired SellerOrderService sellerOrders;
    @Autowired ShoppingService shopping;
    @Autowired ShopWriteTransaction writes;
    private final HttpClient http = HttpClient.newHttpClient();
    private long productId;

    @BeforeEach
    void fixtures() {
        replays.deleteAll();
        sessions.deleteAll();
        orderItems.deleteAll();
        orders.deleteAll();
        addresses.deleteAll();
        customers.deleteAll();
        products.deleteAll();
        productId = product("测试保温杯", 10, 1299);
    }

    private long product(String name, long stock, long price) {
        ProductEntity p = new ProductEntity();
        p.setName(name);
        p.setDescription(name);
        p.setImage("/placeholder.svg");
        p.setStock(stock);
        p.setPriceCents(price);
        p.setStatus(stock == 0 ? ProductStatus.depleted : ProductStatus.active);
        p.setCreatedAt(Instant.now().toString());
        return products.saveAndFlush(p).getId();
    }

    private ObjectNode body(int quantity) {
        ObjectNode b = mapper.createObjectNode().put("currency", "CNY");
        b.putObject("buyer").put("email", " Buyer@Example.com ").put("name", "测试客户")
                .put("phone", "13800000000");
        b.put("fulfillment_address", "上海市测试路 1 号");
        b.putArray("line_items").addObject().put("product_id", String.valueOf(productId)).put("quantity", quantity);
        return b;
    }

    private HttpResponse<String> send(String method, String path, String key, JsonNode body) throws Exception {
        return raw(method, path, key, body == null ? null : body.toString(), "Bearer " + KEY, VERSION);
    }

    private HttpResponse<String> raw(String method, String path, String key, String body, String auth, String version) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (auth != null) b.header("Authorization", auth);
        if (version != null) b.header("API-Version", version);
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private String create(int quantity) throws Exception {
        return json(send("POST", "/checkout_sessions", UUID.randomUUID().toString(), body(quantity)), 201).path("id").asText();
    }

    private String path(String id) { return "/checkout_sessions/" + id; }
    private ObjectNode empty() { return mapper.createObjectNode(); }
    private long stock() { return products.findById(productId).orElseThrow().getStock(); }
    private long total(JsonNode state) { return state.path("totals").get(1).path("amount").asLong(); }

    private void fullState(JsonNode state, String status) {
        assertEquals(status, state.path("status").asText());
        for (String field : List.of("id", "buyer", "currency", "line_items", "totals", "messages", "links"))
            assertTrue(state.has(field), field);
        Set<String> relations = new HashSet<>();
        state.path("links").forEach(link -> relations.add(link.path("rel").asText()));
        assertTrue(relations.containsAll(List.of("self", "complete")));
        assertTrue(state.path("line_items").get(0).path("unit_price").isIntegralNumber());
        assertTrue(state.path("line_items").get(0).path("line_total").isIntegralNumber());
        assertEquals("subtotal", state.path("totals").get(0).path("label").asText());
        assertEquals("total", state.path("totals").get(1).path("label").asText());
    }

    @Test
    void createReturnsPricedStateAndDurableIdempotencyWithoutStockChange() throws Exception {
        ObjectNode request = body(2);
        ((ObjectNode) request.withArray("line_items").get(0)).put("unit_price", 1).put("line_total", 2);
        HttpResponse<String> response = send("POST", "/checkout_sessions", "create-1", request);
        JsonNode state = json(response, 201);
        fullState(state, "in_progress");
        assertEquals(2598, total(state));
        assertEquals("buyer@example.com", state.path("buyer").path("email").asText());
        assertTrue(response.headers().firstValue("Location").orElseThrow().endsWith(state.path("id").asText()));
        assertEquals(10, stock());
        assertEquals(0, orders.count());
        assertEquals(0, customers.count());
        HttpResponse<String> replay = send("POST", "/checkout_sessions", "create-1", request);
        assertEquals(state, json(replay, 201));
        assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElseThrow());
        assertEquals(1, sessions.count());
        assertEquals(1, replays.count());
        // 新服务实例复用同一数据库，证明幂等记录不依赖进程内 Map。
        CheckoutService restarted = new CheckoutService(sessions, replays, products, orders, orderItems, customers, writes, mapper);
        assertTrue(restarted.create(KEY, "create-1", request, "https://shop.example.com").replay());
        assertEquals(state, restarted.retrieve(state.path("id").asText(), "https://shop.example.com"));
    }

    @Test
    void sameKeyDifferentBodyIsRejectedAndObjectFieldOrderDoesNotMatter() throws Exception {
        JsonNode original = json(send("POST", "/checkout_sessions", "key", body(1)), 201);
        json(send("POST", "/checkout_sessions", "key", body(2)), 409);
        ObjectNode reordered = empty();
        ObjectNode b = body(1);
        reordered.set("line_items", b.get("line_items"));
        reordered.set("fulfillment_address", b.get("fulfillment_address"));
        reordered.set("buyer", b.get("buyer"));
        reordered.set("currency", b.get("currency"));
        assertEquals(original, json(send("POST", "/checkout_sessions", "key", reordered), 201));
        assertEquals(1, sessions.count());
    }

    @Test
    void idempotencyKeysAreScopedToCallerAndOperation() throws Exception {
        String id = json(send("POST", "/checkout_sessions", "same", body(1)), 201).path("id").asText();
        json(send("POST", path(id), "same", empty()), 200);
        json(raw("POST", "/checkout_sessions", "same", body(1).toString(), "Bearer second-checkout-key", VERSION), 201);
        assertEquals(2, sessions.count());
    }

    @Test
    void updateReplacesLinesRepricesAndRetrieveReturnsFullState() throws Exception {
        String id = create(1);
        long other = product("第二件商品", 3, 500);
        ObjectNode update = empty();
        update.putObject("buyer").put("name", "新昵称");
        update.putArray("line_items").addObject().put("product_id", productId).put("quantity", 3);
        update.withArray("line_items").addObject().putObject("item").put("id", String.valueOf(other));
        ((ObjectNode) update.withArray("line_items").get(1)).put("quantity", 2);
        JsonNode state = json(send("POST", path(id), "update", update), 200);
        fullState(state, "in_progress");
        assertEquals(4897, total(state));
        assertEquals(3897, state.path("line_items").get(0).path("line_total").asLong());
        assertEquals("buyer@example.com", state.path("buyer").path("email").asText());
        assertEquals(state, json(send("GET", path(id), null, null), 200));
        ObjectNode replacement = empty();
        replacement.putArray("line_items").addObject().put("product_id", other).put("quantity", 1);
        assertEquals(500, total(json(send("POST", path(id), "remove-first", replacement), 200)));
        assertEquals(10, stock());
        assertEquals(3, products.findById(other).orElseThrow().getStock());
    }

    @Test
    void nonexistentSessionAlwaysReturnsProtocol404() throws Exception {
        for (String suffix : List.of("", "/complete", "/cancel")) {
            JsonNode error = json(send("POST", path("missing") + suffix, "missing" + suffix, empty()), 404);
            assertEquals("SESSION_NOT_FOUND", error.path("code").asText());
        }
        assertEquals("SESSION_NOT_FOUND", json(send("GET", path("missing"), null, null), 404).path("code").asText());
    }

    @Test
    void completeCreatesOneOrdinaryOrderAndOnlyDeductsOnce() throws Exception {
        customerService.register("existing", "password123", "123", null, "BUYER@example.com");
        long owner = customers.findByEmail("buyer@example.com").orElseThrow().getId();
        String id = create(2);
        HttpResponse<String> response = send("POST", path(id) + "/complete", "complete", empty());
        JsonNode state = json(response, 200);
        fullState(state, "completed");
        long orderId = state.path("order").path("id").asLong();
        OrderEntity order = orders.findById(orderId).orElseThrow();
        assertEquals(OrderStatus.placed, order.getStatus());
        assertEquals(id, order.getCheckoutSessionId());
        assertEquals(owner, order.getCustomerId());
        assertEquals(2598, order.getTotalCents());
        assertEquals("上海市测试路 1 号", order.getAddressSnapshot());
        assertEquals(2, orderItems.findByOrderIdOrderByIdAsc(orderId).get(0).getQuantity());
        assertEquals(8, stock());
        assertEquals(id, state.path("order").path("checkout_session_id").asText());
        assertEquals("https://shop.example.com/orders.html?orderId=" + orderId, state.path("order").path("permalink_url").asText());
        HttpResponse<String> replay = send("POST", path(id) + "/complete", "complete", empty());
        assertEquals(state, json(replay, 200));
        assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElseThrow());
        JsonNode conflict = json(send("POST", path(id) + "/complete", "another-key", empty()), 409);
        assertEquals("ORDER_ALREADY_EXISTS", conflict.path("code").asText());
        assertEquals(orderId, conflict.path("order").path("id").asLong());
        assertEquals(1, orders.count());
        assertEquals(1, customers.count());
        assertEquals(8, stock());
    }

    @Test
    void pendingBuyerCannotLoginAndRegistrationClaimsOriginalCustomerAndOrders() throws Exception {
        String id = create(1);
        long orderId = json(send("POST", path(id) + "/complete", "complete", empty()), 200).path("order").path("id").asLong();
        CustomerEntity pending = customers.findByEmail("buyer@example.com").orElseThrow();
        assertTrue(pending.isPendingClaim());
        assertEquals("", pending.getPasswordHash());
        assertThrows(Exception.class, () -> customerService.login(pending.getUsername(), ""));
        HttpResponse<String> registration = raw("POST", "/api/customer/register", null,
                "{\"username\":\"claimed\",\"password\":\"password123\",\"phone\":\"13800000000\",\"email\":\"BUYER@example.com\"}", null, null);
        assertEquals(pending.getId().longValue(), json(registration, 201).path("id").asLong());
        assertFalse(customers.findById(pending.getId()).orElseThrow().isPendingClaim());
        assertEquals(1, customers.count());
        String token = customerService.login("claimed", "password123");
        assertEquals(orderId, orderService.listMine(token, 1, 10).path("items").get(0).path("id").asLong());
        assertEquals(orderId, orderService.detail(token, orderId).path("id").asLong());
        assertThrows(Exception.class, () -> customerService.register("hijack", "password123", "123", null, "buyer@example.com"));
        assertThrows(Exception.class, () -> customerService.login("claimed", "wrong"));
    }

    @Test
    void agentOrderFollowsExistingPaymentShippingReceiptFlowAndOwnership() throws Exception {
        customerService.register("buyer", "password123", "123", null, "buyer@example.com");
        String buyer = customerService.login("buyer", "password123");
        String id = create(1);
        long orderId = json(send("POST", path(id) + "/complete", "complete", empty()), 200).path("order").path("id").asLong();
        customerService.register("stranger", "password123", "123", null);
        String stranger = customerService.login("stranger", "password123");
        assertThrows(Exception.class, () -> orderService.detail(stranger, orderId));
        assertEquals("paid", orderService.pay(buyer, orderId, "alipay", true).path("status").asText());
        String seller = UUID.randomUUID().toString();
        assertTrue(shopping.login("admin", "admin1234", seller));
        sellerOrders.advance(seller, orderId, "confirmed", null, null);
        sellerOrders.advance(seller, orderId, "packed", null, null);
        sellerOrders.advance(seller, orderId, "shipped", "SF123456", "sf");
        assertEquals("completed", orderService.confirmReceipt(buyer, orderId).path("status").asText());
        assertEquals(9, stock());
    }

    @Test
    void cancellationAndTerminalGuardsNeverAlterStock() throws Exception {
        String canceled = create(2);
        JsonNode state = json(send("POST", path(canceled) + "/cancel", "cancel", null), 200);
        fullState(state, "canceled");
        assertEquals(state, json(send("POST", path(canceled) + "/cancel", "cancel", empty()), 200));
        json(send("POST", path(canceled) + "/cancel", "new-cancel", empty()), 405);
        json(send("POST", path(canceled), "update", body(3)), 405);
        json(send("POST", path(canceled) + "/complete", "complete", empty()), 405);
        assertEquals(10, stock());
        assertEquals(0, orders.count());
        String completed = create(1);
        json(send("POST", path(completed) + "/complete", "complete", empty()), 200);
        json(send("POST", path(completed) + "/cancel", "cancel", empty()), 405);
        json(send("POST", path(completed), "update", body(2)), 405);
        assertEquals(9, stock());
    }

    @Test
    void insufficientSecondLineDoesNotCreateCustomerOrderOrDeductFirstLine() throws Exception {
        long scarce = product("仅一件", 1, 900);
        ObjectNode b = body(1);
        b.withArray("line_items").addObject().put("product_id", scarce).put("quantity", 2);
        String id = json(send("POST", "/checkout_sessions", "create", b), 201).path("id").asText();
        JsonNode error = json(send("POST", path(id) + "/complete", "complete", empty()), 409);
        assertEquals("STOCK_NOT_ENOUGH", error.path("code").asText());
        assertEquals("line_items[1].quantity", error.path("param").asText());
        assertEquals(10, stock());
        assertEquals(1, products.findById(scarce).orElseThrow().getStock());
        assertEquals(0, orders.count());
        assertEquals(0, customers.count());
        assertEquals("in_progress", json(send("GET", path(id), null, null), 200).path("status").asText());
    }

    @Test
    void soldOutAndWithdrawnProductsAreRejectedAtCompletion() throws Exception {
        String id = create(1);
        ProductEntity p = products.findById(productId).orElseThrow();
        p.setStock(0);
        p.setStatus(ProductStatus.depleted);
        products.saveAndFlush(p);
        assertEquals("STOCK_NOT_ENOUGH", json(send("POST", path(id) + "/complete", "stock", empty()), 409).path("code").asText());
        p = products.findById(productId).orElseThrow();
        p.setStatus(ProductStatus.withdrawn);
        products.saveAndFlush(p);
        assertEquals("PRODUCT_NOT_FOUND", json(send("POST", path(id) + "/complete", "withdrawn", empty()), 404).path("code").asText());
        assertEquals(0, orders.count());
    }

    @Test
    void orderAndSessionAndStockAndReplayRollBackTogetherOnOrderLineFailure() throws Exception {
        String id = create(2);
        doThrow(new IllegalStateException("simulated line persistence failure")).when(orderItems).saveAndFlush(any(OrderItemEntity.class));
        assertEquals("INTERNAL_ERROR", json(send("POST", path(id) + "/complete", "complete", empty()), 500).path("code").asText());
        assertEquals(10, stock());
        assertEquals(0, orders.count());
        assertEquals(0, customers.count());
        assertEquals(1, replays.count());
        assertEquals("in_progress", json(send("GET", path(id), null, null), 200).path("status").asText());
        reset(orderItems);
        json(send("POST", path(id) + "/complete", "complete", empty()), 200);
        assertEquals(8, stock());
        assertEquals(1, orders.count());
    }

    @Test
    void concurrentSameCreateKeyCreatesExactlyOneSession() throws Exception {
        List<HttpResponse<String>> results = concurrently(() -> send("POST", "/checkout_sessions", "same-create", body(1)));
        String id = json(results.get(0), 201).path("id").asText();
        for (var response : results) assertEquals(id, json(response, 201).path("id").asText());
        assertEquals(1, sessions.count());
        assertEquals(10, stock());
    }

    @Test
    void concurrentCompleteKeysCannotCreateTwoOrders() throws Exception {
        String id = create(1);
        List<HttpResponse<String>> results = concurrently(() -> send("POST", path(id) + "/complete", UUID.randomUUID().toString(), empty()));
        assertEquals(1, results.stream().filter(r -> r.statusCode() == 200).count());
        assertEquals(3, results.stream().filter(r -> r.statusCode() == 409).count());
        assertEquals(1, orders.count());
        assertEquals(9, stock());
    }

    @Test
    void twoSessionsCompetingForLastUnitDoNotOversell() throws Exception {
        ProductEntity p = products.findById(productId).orElseThrow();
        p.setStock(1);
        products.saveAndFlush(p);
        String first = create(1), second = create(1);
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        List<HttpResponse<String>> results = concurrently(() -> send("POST", path(sequence.getAndIncrement() % 2 == 0 ? first : second)
                + "/complete", UUID.randomUUID().toString(), empty()));
        assertEquals(1, results.stream().filter(r -> r.statusCode() == 200).count());
        assertTrue(results.stream().allMatch(r -> r.statusCode() == 200 || r.statusCode() == 409));
        assertEquals(1, orders.count());
        assertEquals(0, stock());
    }

    private List<HttpResponse<String>> concurrently(Callable<HttpResponse<String>> action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) tasks.add(pool.submit(() -> { start.await(); return action.call(); }));
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (var task : tasks) responses.add(task.get(30, TimeUnit.SECONDS));
            return responses;
        } finally { pool.shutdownNow(); }
    }

    @Test
    void authVersionAndIdempotencyAreRequired() throws Exception {
        for (String auth : Arrays.asList(null, "Bearer wrong", "Basic " + KEY)) {
            assertEquals("UNAUTHORIZED", json(raw("POST", "/checkout_sessions", "create", body(1).toString(), auth, VERSION), 401).path("code").asText());
        }
        for (String version : Arrays.asList(null, "old-version")) {
            assertEquals("$.headers.API-Version", json(raw("POST", "/checkout_sessions", "create", body(1).toString(), "Bearer " + KEY, version), 400).path("param").asText());
        }
        assertEquals("header.Idempotency-Key", json(send("POST", "/checkout_sessions", null, body(1)), 400).path("param").asText());
        String id = create(1);
        for (String suffix : List.of("", "/complete", "/cancel")) {
            json(raw("POST", path(id) + suffix, "unauthorized", "{}", null, VERSION), 401);
            json(send("POST", path(id) + suffix, null, empty()), 400);
        }
        json(raw("GET", path(id), null, null, null, VERSION), 401);
        assertEquals(10, stock());
    }

    @Test
    void malformedAndInvalidBodiesUseProtocolErrorsAndLeaveNoSessions() throws Exception {
        List<String> invalid = new ArrayList<>(List.of("{", "[]", "null", "{}"));
        ObjectNode b = body(1); b.put("currency", "USD"); invalid.add(b.toString());
        b = body(1); b.withObject("buyer").put("email", "bad"); invalid.add(b.toString());
        b = body(1); b.putArray("line_items"); invalid.add(b.toString());
        for (String quantity : List.of("0", "-1", "1.5", "\"2\"", "2147483648")) {
            b = body(1); ((ObjectNode) b.withArray("line_items").get(0)).set("quantity", mapper.readTree(quantity)); invalid.add(b.toString());
        }
        b = body(1); b.withArray("line_items").add(b.withArray("line_items").get(0).deepCopy()); invalid.add(b.toString());
        for (String input : invalid) {
            JsonNode error = json(raw("POST", "/checkout_sessions", UUID.randomUUID().toString(), input, "Bearer " + KEY, VERSION), 400);
            assertEquals("INVALID_PARAMS", error.path("code").asText());
            for (String field : List.of("type", "code", "message", "param")) assertTrue(error.has(field), input);
        }
        assertEquals(0, sessions.count());
        assertEquals(0, replays.count());
        assertEquals(10, stock());
    }

    /** 平台「测试连接」按协议示例发请求：buyer 可只有 id/name（无 email/phone），create 必须 201；complete 才要求 phone。 */
    @Test
    void protocolExamplePayloadsAreAcceptedAndPhoneRequiredAtComplete() throws Exception {
        // 与《接入协议.md》4.1 示例一致：buyer 只有 id/name，无 email/phone
        ObjectNode example = mapper.createObjectNode().put("currency", "CNY");
        example.putObject("buyer").put("id", "buyer-01").put("name", "顾客");
        example.putArray("line_items").addObject().put("id", String.valueOf(productId)).put("quantity", 1);

        HttpResponse<String> created = send("POST", "/checkout_sessions", UUID.randomUUID().toString(), example);
        JsonNode state = json(created, 201);
        assertEquals("buyer-01", state.path("buyer").path("id").asText());
        assertEquals("顾客", state.path("buyer").path("name").asText());
        String id = state.path("id").asText();

        // complete 缺 phone → 400 INVALID_PARAMS，param=$.buyer.phone，且库存不变
        HttpResponse<String> missingPhone = send("POST", path(id) + "/complete", UUID.randomUUID().toString(), empty());
        JsonNode error = json(missingPhone, 400);
        assertEquals("INVALID_PARAMS", error.path("code").asText());
        assertEquals("$.buyer.phone", error.path("param").asText());
        assertEquals(10, stock());
        assertEquals(0, orders.count());

        // 更新补上 phone 后可完成下单
        ObjectNode patch = mapper.createObjectNode();
        patch.putObject("buyer").put("phone", "13800000000");
        assertEquals(200, send("POST", path(id), UUID.randomUUID().toString(), patch).statusCode());
        assertEquals(200, send("POST", path(id) + "/complete", UUID.randomUUID().toString(), empty()).statusCode());
        assertEquals(9, stock());
        assertEquals(1, orders.count());
        assertEquals("13800000000", customers.findByPhone("13800000000").orElseThrow().getPhone());

        // 无 buyer 的最小 payload 也可 create（平台测试连接兼容）
        ObjectNode minimal = mapper.createObjectNode();
        minimal.putArray("line_items").addObject().put("id", String.valueOf(productId)).put("quantity", 1);
        assertEquals(201, send("POST", "/checkout_sessions", UUID.randomUUID().toString(), minimal).statusCode());
    }

    @Test
    void existingAndNewBuyersReceiveTheSameCompletedContract() throws Exception {
        String registeredPhone = "13800000001";
        String newPhone = "13800000002";
        long registeredId = customerService.register("existing-checkout", "password123", registeredPhone, null).path("id").asLong();
        assertTrue(customers.findByPhone(newPhone).isEmpty());

        ObjectNode quote = empty();
        quote.putArray("line_items").addObject().put("id", Long.toString(productId)).put("quantity", 1);
        for (String phone : List.of(registeredPhone, newPhone)) {
            String id = json(send("POST", "/checkout_sessions", UUID.randomUUID().toString(), quote), 201)
                    .path("id").asText();
            ObjectNode confirm = empty();
            confirm.putObject("buyer").put("phone", phone);
            confirm.putObject("shipping_address").put("address", "测试路 1 号");
            String key = UUID.randomUUID().toString();
            JsonNode completed = json(send("POST", path(id) + "/complete", key, confirm), 200);
            fullState(completed, "completed");
            JsonNode order = completed.path("order");
            String orderNumber = order.path("id").textValue();
            assertNotNull(orderNumber);
            assertEquals(id, order.path("checkout_session_id").asText());
            assertTrue(order.path("permalink_url").asText().endsWith("?orderId=" + orderNumber));
            var customer = customers.findByPhone(phone).orElseThrow();
            var saved = orders.findById(Long.parseLong(orderNumber)).orElseThrow();
            assertEquals(customer.getId(), saved.getCustomerId());
            assertEquals("测试路 1 号", saved.getAddressSnapshot());
            assertEquals(phone.equals(newPhone), customer.isPendingClaim());
            if (phone.equals(registeredPhone)) assertEquals(registeredId, customer.getId());

            // Simulate a response recorded by the previous release before replaying the same request.
            for (var cached : replays.findAll()) {
                ObjectNode old = (ObjectNode) mapper.readTree(cached.getResponseJson());
                if (!order.equals(old.path("order"))) continue;
                ((ObjectNode) old.path("order")).put("id", saved.getId());
                old.path("totals").forEach(value -> ((ObjectNode) value).remove("label"));
                cached.setResponseJson(old.toString());
                replays.saveAndFlush(cached);
            }
            HttpResponse<String> replay = send("POST", path(id) + "/complete", key, confirm);
            assertEquals(completed, json(replay, 200));
            assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElseThrow());
        }
        assertEquals(2, orders.count());
        assertEquals(8, stock());
    }
}
