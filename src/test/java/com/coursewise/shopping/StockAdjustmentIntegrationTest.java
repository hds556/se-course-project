package com.coursewise.shopping;

import com.coursewise.shopping.domain.*;
import com.coursewise.shopping.repository.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** #14206: isolated SQLite fixtures and actual HTTP requests for both stock update paths. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StockAdjustmentIntegrationTest {
    private static final Path ROOT = temporaryRoot();
    private static final EnumSet<OrderStatus> BLOCKING = EnumSet.of(
            OrderStatus.paid, OrderStatus.confirmed, OrderStatus.packed);

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + ROOT.resolve("stock.db"));
        properties.add("shopping.upload-dir", () -> ROOT.resolve("uploads").toString());
        properties.add("shopping.legacy-data-file", () -> ROOT.resolve("absent.json").toString());
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        properties.add("logging.level.root", () -> "WARN");
    }

    @LocalServerPort int port;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;
    @Autowired ShoppingService auth;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private ProductEntity product;
    private long leafId;
    private String session;

    @BeforeEach
    void fixtures() {
        orderItems.deleteAll();
        orders.deleteAll();
        products.deleteAll();
        categories.deleteAll();
        CategoryEntity parent = new CategoryEntity();
        parent.setName("库存测试一级");
        parent = categories.saveAndFlush(parent);
        CategoryEntity leaf = new CategoryEntity();
        leaf.setName("库存测试二级");
        leaf.setParentId(parent.getId());
        leafId = categories.saveAndFlush(leaf).getId();
        product = newProduct("库存测试商品", 5, ProductStatus.active);
        session = UUID.randomUUID().toString();
        assertTrue(auth.login("admin", "admin1234", session));
    }

    @ParameterizedTest(name = "stock endpoint: {0}")
    @EnumSource(OrderStatus.class)
    void stockEndpointChecksEveryOrderStage(OrderStatus status) throws Exception {
        OrderEntity order = orderFor(product, status);
        HttpResponse<String> response = patchStock(product, 0);
        assertStageResult(status, response, order);
    }

    @ParameterizedTest(name = "legacy edit endpoint: {0}")
    @EnumSource(OrderStatus.class)
    void combinedEditChecksEveryOrderStage(OrderStatus status) throws Exception {
        OrderEntity order = orderFor(product, status);
        HttpResponse<String> response = patch("/api/admin/products/" + product.getId(),
                mapper.writeValueAsString(Map.of("stock", 0, "categoryId", leafId,
                        "version", product.getVersion())), true);
        assertStageResult(status, response, order);
    }

    @ParameterizedTest(name = "positive stock allowed: {0}")
    @EnumSource(value = OrderStatus.class, names = {"paid", "confirmed", "packed"})
    void paidOrdersDoNotPreventPositiveStockChanges(OrderStatus status) throws Exception {
        orderFor(product, status);
        assertEquals(200, patchStock(product, 2).statusCode());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(2L, stored.getStock());
        assertEquals(ProductStatus.active, stored.getStatus());
    }

    @Test
    void depletedStockRecoversOnlyWhenStockBecomesPositive() throws Exception {
        product.setStock(0);
        product.setStatus(ProductStatus.depleted);
        product.setOfflineAt("2026-11-29T01:00:00Z");
        product = products.saveAndFlush(product);
        assertEquals(200, patchStock(product, 3).statusCode());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(3L, stored.getStock());
        assertEquals(ProductStatus.active, stored.getStatus());
        assertNull(stored.getOfflineAt());
    }

    @Test
    void manuallyWithdrawnStockChangeNeverRelistsProduct() throws Exception {
        product.setStatus(ProductStatus.withdrawn);
        product.setOfflineAt("2026-11-29T01:00:00Z");
        product = products.saveAndFlush(product);
        assertEquals(200, patchStock(product, 8).statusCode());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(8L, stored.getStock());
        assertEquals(ProductStatus.withdrawn, stored.getStatus());
        assertEquals("2026-11-29T01:00:00Z", stored.getOfflineAt());
    }

    @Test
    void zeroStockGuardAlsoCoversWithdrawnLegacyRowsWithPaidOrders() throws Exception {
        // Imported rows may combine an offline product with a not-yet-shipped paid order.
        product.setStatus(ProductStatus.withdrawn);
        product.setOfflineAt("2026-11-29T01:00:00Z");
        product = products.saveAndFlush(product);
        orderFor(product, OrderStatus.paid);
        HttpResponse<String> response = patchStock(product, 0);
        assertEquals(409, response.statusCode(), response.body());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(5L, stored.getStock());
        assertEquals(ProductStatus.withdrawn, stored.getStatus());
        assertEquals(product.getVersion(), stored.getVersion());
        assertEquals("2026-11-29T01:00:00Z", stored.getOfflineAt());
    }

    @Test
    void unrelatedProductsPaidOrderDoesNotBlockAdjustment() throws Exception {
        ProductEntity other = newProduct("其他商品", 9, ProductStatus.active);
        orderFor(other, OrderStatus.paid);
        assertEquals(200, patchStock(product, 0).statusCode());
        assertEquals(0L, products.findById(product.getId()).orElseThrow().getStock());
        assertEquals(9L, products.findById(other.getId()).orElseThrow().getStock());
    }

    @Test
    void duplicateLinesCountOneBlockingOrderAndLeaveProductUnchanged() throws Exception {
        OrderEntity order = orderFor(product, OrderStatus.paid);
        orderLine(order, product);
        HttpResponse<String> response = patchStock(product, 0);
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.body().contains("存在已付款订单（1 笔）"), response.body());
        assertEquals(5L, products.findById(product.getId()).orElseThrow().getStock());
    }

    @ParameterizedTest(name = "invalid stock payload: {0}")
    @ValueSource(strings = {"-1", "1.5", "\"2\"", "9007199254740992", "9223372036854775808", "null"})
    void invalidStockCannotModifyProduct(String stockJson) throws Exception {
        HttpResponse<String> response = patch("/api/admin/products/" + product.getId() + "/stock",
                "{\"stock\":" + stockJson + "}", true);
        assertEquals(400, response.statusCode(), response.body());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(5L, stored.getStock());
        assertEquals(product.getVersion(), stored.getVersion());
    }

    @Test
    void staleStockVersionCannotOverwriteLatestProduct() throws Exception {
        assertEquals(200, patchStock(product, 6).statusCode());
        HttpResponse<String> stale = patchStock(product, 7);
        assertEquals(409, stale.statusCode(), stale.body());
        assertEquals(6L, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void stockEndpointRequiresSellerSession() throws Exception {
        HttpResponse<String> response = patch("/api/admin/products/" + product.getId() + "/stock",
                "{\"stock\":0}", false);
        assertEquals(401, response.statusCode(), response.body());
        assertEquals(5L, products.findById(product.getId()).orElseThrow().getStock());
    }

    private void assertStageResult(OrderStatus status, HttpResponse<String> response, OrderEntity order) {
        boolean blocked = BLOCKING.contains(status);
        assertEquals(blocked ? 409 : 200, response.statusCode(), response.body());
        ProductEntity stored = products.findById(product.getId()).orElseThrow();
        assertEquals(blocked ? 5L : 0L, stored.getStock());
        assertEquals(blocked ? ProductStatus.active : ProductStatus.depleted, stored.getStatus());
        if (blocked) {
            assertEquals(product.getVersion(), stored.getVersion());
            assertNull(stored.getOfflineAt());
            assertTrue(response.body().contains("存在已付款订单"));
        }
        assertEquals(status, orders.findById(order.getId()).orElseThrow().getStatus());
    }

    private ProductEntity newProduct(String name, long stock, ProductStatus status) {
        ProductEntity p = new ProductEntity();
        p.setName(name);
        p.setDescription("");
        p.setDescriptionText("");
        p.setCategoryId(leafId);
        p.setImagesJson("[]");
        p.setImage("");
        p.setPriceCents(1250);
        p.setStock(stock);
        p.setStatus(status);
        p.setCreatedAt(Instant.now().toString());
        return products.saveAndFlush(p);
    }

    private OrderEntity orderFor(ProductEntity p, OrderStatus status) {
        OrderEntity order = new OrderEntity();
        order.setCustomerId(1L);
        order.setTotalCents(1250);
        order.setStatus(status);
        order.setCreatedAt(Instant.now().toString());
        if (status.isPaidStage()) order.setPayChannel(PayChannel.values()[0]);
        if (status == OrderStatus.shipped || status == OrderStatus.completed) {
            order.setTrackingNo("STOCKTEST001");
            order.setShipCompany(ShipCompany.values()[0]);
            order.setShippedAt(Instant.now().toString());
        }
        order = orders.saveAndFlush(order);
        orderLine(order, p);
        return order;
    }

    private void orderLine(OrderEntity order, ProductEntity p) {
        OrderItemEntity item = new OrderItemEntity();
        item.setOrderId(order.getId());
        item.setProductId(p.getId());
        item.setProductName(p.getName());
        item.setUnitPriceCents(p.getPriceCents());
        item.setQuantity(1);
        orderItems.saveAndFlush(item);
    }

    private HttpResponse<String> patchStock(ProductEntity p, long stock) throws Exception {
        return patch("/api/admin/products/" + p.getId() + "/stock",
                mapper.writeValueAsString(Map.of("stock", stock, "version", p.getVersion())), true);
    }

    private HttpResponse<String> patch(String path, String json, boolean loggedIn) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json");
        if (loggedIn) request.header("Cookie", "seller_session=" + session);
        return http.send(request.method("PATCH", HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Path temporaryRoot() {
        try { return Files.createTempDirectory("challenge-c-stock-"); }
        catch (IOException error) { throw new ExceptionInInitializerError(error); }
    }
}
