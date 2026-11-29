package com.coursewise.shopping;

import com.coursewise.shopping.domain.*;
import com.coursewise.shopping.repository.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 挑战需求 C · 14261/14262/14263 售后集成验证。
 *
 * <p>使用独立 SQLite 和上传目录；订单与明细夹具从公开实体/仓储创建，
 * 售后全部通过实际控制器执行，不依赖售后实现类或表名。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AfterSaleIntegrationTest {
    private static final Path TEMP;
    private static final Path UPLOADS;
    private static final int MAX_IMAGE = 5 * 1024 * 1024;
    static {
        try {
            TEMP = Files.createTempDirectory("after-sale-integration-");
            UPLOADS = Files.createDirectories(TEMP.resolve("uploads"));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP.resolve("test.db"));
        registry.add("shopping.upload-dir", () -> UPLOADS.toString());
        registry.add("shopping.legacy-data-file", () -> TEMP.resolve("absent.json").toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired OrderRepository orders;
    @Autowired OrderItemRepository orderItems;

    private Cookie seller;
    private Cookie owner;
    private Cookie otherBuyer;
    private long ownerId;
    private long leafId;

    @BeforeAll
    void identities() throws Exception {
        seller = mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"admin\",\"password\":\"admin1234\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("seller_session");
        assertNotNull(seller);
        owner = register("aftersale_owner");
        otherBuyer = register("aftersale_other");
        ownerId = read(mvc.perform(get("/api/customer/me").cookie(owner)).andExpect(status().isOk()))
                .path("id").asLong();
        CategoryEntity parent = new CategoryEntity();
        parent.setName("售后测试一级");
        parent = categories.saveAndFlush(parent);
        CategoryEntity leaf = new CategoryEntity();
        leaf.setParentId(parent.getId());
        leaf.setName("售后测试二级");
        leafId = categories.saveAndFlush(leaf).getId();
    }

    @ParameterizedTest(name = "14261 发货后可申请，订单状态不变：{0}")
    @ValueSource(strings = {"shipped", "completed"})
    void shippedAndCompletedCanCreatePendingWithoutChangingOrder(String state) throws Exception {
        Fixture f = fixture(state, ProductStatus.active, 5);
        JsonNode created = create(f);
        assertEquals("pending", created.path("status").asText());
        assertEquals(f.orderId, created.path("orderId").asLong());
        assertEquals(f.itemId, created.path("orderItemId").asLong());
        assertEquals(state, orders.findById(f.orderId).orElseThrow().getStatus().code());
        assertEquals(5L, stock(f.productId));
        assertEquals(7L, stock(f.otherProductId));
    }

    @ParameterizedTest(name = "14261 未到售后窗口或已取消时拒绝：{0}")
    @ValueSource(strings = {"placed", "pending_payment", "paid", "confirmed", "packed", "cancelled"})
    void otherOrderStatesRejectCreation(String state) throws Exception {
        Fixture f = fixture(state, ProductStatus.active, 5);
        int before = mine().size();
        mvc.perform(ownApplication(f)).andExpect(status().isConflict());
        assertEquals(before, mine().size());
        assertEquals(state, orders.findById(f.orderId).orElseThrow().getStatus().code());
    }

    @Test
    void titleIsRequiredButDescriptionAndImagesAreOptional() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        mvc.perform(multipart("/api/after-sales").cookie(owner)
                .param("orderId", Long.toString(f.orderId)).param("orderItemId", Long.toString(f.itemId))
                .param("title", "   ")).andExpect(status().isBadRequest());
        JsonNode minimal = read(mvc.perform(multipart("/api/after-sales").cookie(owner)
                        .param("orderId", Long.toString(f.orderId)).param("orderItemId", Long.toString(f.itemId))
                        .param("title", "商品破损"))
                .andExpect(status().isCreated()));
        assertEquals("pending", minimal.path("status").asText());
    }

    @Test
    void aSecondPendingApplicationOnTheSameLineIsBlocked() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long first = create(f).path("id").asLong();
        mvc.perform(ownApplication(f)).andExpect(status().isConflict());
        assertEquals(1, countForItem(mine(), f.itemId));
        assertEquals("pending", find(mine(), first).path("status").asText());
    }

    @Test
    void orderOwnershipAndOrderItemRelationshipAreEnforced() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        mvc.perform(application(f)).andExpect(status().isUnauthorized());
        mvc.perform(application(f).cookie(otherBuyer)).andExpect(status().isNotFound());
        Fixture another = fixture("completed", ProductStatus.active, 5);
        mvc.perform(multipart("/api/after-sales").cookie(owner)
                        .param("orderId", Long.toString(another.orderId))
                        .param("orderItemId", Long.toString(f.itemId)).param("title", "错误的明细关联"))
                .andExpect(status().is4xxClientError());
        assertEquals(0, countForItem(mine(), f.itemId));
    }

    @Test
    void listsOnlyExposeTheOwnersRequestsAndSellerCanSeeThem() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long id = create(f).path("id").asLong();
        assertEquals("pending", find(mine(), id).path("status").asText());
        JsonNode outsiders = read(mvc.perform(get("/api/after-sales").cookie(otherBuyer))
                .andExpect(status().isOk())).path("items");
        assertNull(findOrNull(outsiders, id));
        JsonNode all = read(mvc.perform(get("/api/admin/after-sales").cookie(seller))
                .andExpect(status().isOk())).path("items");
        assertEquals("pending", find(all, id).path("status").asText());
        mvc.perform(get("/api/after-sales")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/after-sales")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/after-sales").cookie(owner)).andExpect(status().isUnauthorized());
    }

    @Test
    void pendingOwnerCanCloseAndApplyAgainWithoutInventoryOrOrderChanges() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long id = create(f).path("id").asLong();
        mvc.perform(post("/api/after-sales/{id}/cancel", id).cookie(otherBuyer))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/after-sales/{id}/cancel", id).cookie(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("closed"));
        mvc.perform(post("/api/after-sales/{id}/cancel", id).cookie(owner))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/admin/after-sales/{id}/refund", id).cookie(seller))
                .andExpect(status().isConflict());
        long replacement = create(f).path("id").asLong();
        assertNotEquals(id, replacement);
        assertEquals("closed", find(mine(), id).path("status").asText());
        assertEquals("pending", find(mine(), replacement).path("status").asText());
        assertEquals(5L, stock(f.productId));
        assertEquals(OrderStatus.completed, orders.findById(f.orderId).orElseThrow().getStatus());
    }

    @Test
    void sellerRefundIsLineSubtotalOnlyAndDoesNotRestockOrCancelCompletedOrder() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long id = create(f).path("id").asLong();
        long otherId = create(f, f.otherItemId).path("id").asLong();
        JsonNode refunded = action(id, "refund");
        assertEquals("completed", refunded.path("status").asText());
        assertEquals("refund", refunded.path("resolution").asText());
        assertEquals(f.refundCents, refunded.path("refundAmountCents").asLong());
        assertEquals(5L, stock(f.productId));
        assertEquals(7L, stock(f.otherProductId));
        assertEquals(OrderStatus.completed, orders.findById(f.orderId).orElseThrow().getStatus());
        assertEquals("pending", find(mine(), otherId).path("status").asText());
        assertEquals(2, orderItems.findByOrderIdOrderByIdAsc(f.orderId).size());
    }

    @ParameterizedTest(name = "14263 退货回补选中明细，订单原状态={0}")
    @ValueSource(strings = {"shipped", "completed"})
    void returnRefundRestoresOnlyTheLineAndUsesCorrectOrderTerminalState(String state) throws Exception {
        Fixture f = fixture(state, ProductStatus.depleted, 0);
        long id = create(f).path("id").asLong();
        long unaffected = create(f, f.otherItemId).path("id").asLong();
        JsonNode result = action(id, "receive-return");
        assertEquals("completed", result.path("status").asText());
        assertEquals("return_refund", result.path("resolution").asText());
        assertEquals(f.refundCents, result.path("refundAmountCents").asLong());
        assertEquals(2L, stock(f.productId), "整条明细数量为2，必须完整回补");
        assertEquals(ProductStatus.active, products.findById(f.productId).orElseThrow().getStatus());
        assertEquals(7L, stock(f.otherProductId), "退一条明细不能回补同订单其他商品");
        assertEquals("shipped".equals(state) ? OrderStatus.cancelled : OrderStatus.completed,
                orders.findById(f.orderId).orElseThrow().getStatus());
        assertEquals("pending", find(mine(), unaffected).path("status").asText());
    }

    @Test
    void returnedManuallyWithdrawnItemIsRestockedButNeverRelisted() throws Exception {
        Fixture f = fixture("completed", ProductStatus.withdrawn, 0);
        action(create(f).path("id").asLong(), "receive-return");
        ProductEntity p = products.findById(f.productId).orElseThrow();
        assertEquals(2L, p.getStock());
        assertEquals(ProductStatus.withdrawn, p.getStatus());
    }

    @Test
    void exchangeCompletionDoesNotMoveStockOrMoneyAndAllowsAFutureApplication() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long id = create(f).path("id").asLong();
        JsonNode result = action(id, "complete");
        assertEquals("completed", result.path("status").asText());
        assertEquals("exchange", result.path("resolution").asText());
        assertEquals(0L, result.path("refundAmountCents").asLong());
        assertEquals(5L, stock(f.productId));
        assertEquals(OrderStatus.completed, orders.findById(f.orderId).orElseThrow().getStatus());
        mvc.perform(post("/api/after-sales/{id}/cancel", id).cookie(owner))
                .andExpect(status().isConflict());
        assertNotEquals(id, create(f).path("id").asLong());
    }

    @ParameterizedTest(name = "14263 换货不可用时退款兜底：{0}")
    @ValueSource(strings = {"depleted", "withdrawn"})
    void unavailableExchangeFallsBackToRefundWithoutRestocking(String productState) throws Exception {
        long stock = "withdrawn".equals(productState) ? 5L : 0L;
        Fixture f = fixture("completed", ProductStatus.of(productState), stock);
        JsonNode result = action(create(f).path("id").asLong(), "complete");
        assertEquals("completed", result.path("status").asText());
        assertEquals("refund", result.path("resolution").asText());
        assertEquals(f.refundCents, result.path("refundAmountCents").asLong());
        assertEquals(stock, stock(f.productId));
        assertEquals(productState, products.findById(f.productId).orElseThrow().getStatus().code());
    }

    @Test
    void completedRequestCannotRefundOrRestoreStockAgain() throws Exception {
        Fixture f = fixture("completed", ProductStatus.depleted, 0);
        long id = create(f).path("id").asLong();
        action(id, "receive-return");
        for (String verb : List.of("refund", "receive-return", "complete")) {
            mvc.perform(post("/api/admin/after-sales/{id}/{verb}", id, verb).cookie(seller))
                    .andExpect(status().isConflict());
        }
        assertEquals(2L, stock(f.productId));
        assertEquals(f.refundCents, find(mine(), id).path("refundAmountCents").asLong());
    }

    @Test
    void sellerActionsRequireSellerAuthenticationAndLeavePendingRequestUnchanged() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long id = create(f).path("id").asLong();
        for (String verb : List.of("refund", "receive-return", "complete")) {
            mvc.perform(post("/api/admin/after-sales/{id}/{verb}", id, verb))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post("/api/admin/after-sales/{id}/{verb}", id, verb).cookie(owner))
                    .andExpect(status().isUnauthorized());
        }
        assertEquals("pending", find(mine(), id).path("status").asText());
        assertEquals(5L, stock(f.productId));
    }

    @Test
    void validPngAndJpegCanOnlyBeReadByTheirOwnerOrSeller() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        byte[] png = image("png");
        byte[] jpg = image("jpg");
        JsonNode created = read(mvc.perform(ownApplication(f)
                        .file(new MockMultipartFile("images", "proof.png", "image/png", png))
                        .file(new MockMultipartFile("images", "proof.jpg", "image/jpeg", jpg)))
                .andExpect(status().isCreated()));
        long id = created.path("id").asLong();
        String imagePath = "/api/after-sales/" + id + "/images/0";
        assertArrayEquals(png, mvc.perform(get(imagePath).cookie(owner)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        mvc.perform(get(imagePath)).andExpect(status().isUnauthorized());
        mvc.perform(get(imagePath).cookie(otherBuyer)).andExpect(status().isNotFound());
        assertArrayEquals(jpg, mvc.perform(get("/api/admin/after-sales/{id}/images/1", id).cookie(seller))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        mvc.perform(get("/api/admin/after-sales/{id}/images/0", id).cookie(owner))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/after-sales/{id}/images/99", id).cookie(owner))
                .andExpect(status().isNotFound());
    }

    @Test
    void tenImagesAndForgedOrEmptyImagesAreRejectedWithoutWritingEvidenceFiles() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long before = storedFileCount();
        var ten = ownApplication(f);
        for (int i = 0; i < 10; i++) ten.file(new MockMultipartFile("images", i + ".png", "image/png", image("png")));
        mvc.perform(ten).andExpect(status().isBadRequest());
        for (MockMultipartFile file : List.of(
                new MockMultipartFile("images", "fake.png", "image/png", "not an image".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("images", "empty.png", "image/png", new byte[0]),
                new MockMultipartFile("images", "bad.gif", "image/gif", image("png")),
                new MockMultipartFile("images", "mismatch.jpg", "image/jpeg", image("png")))) {
            mvc.perform(ownApplication(f).file(file)).andExpect(status().isBadRequest());
        }
        assertEquals(0, countForItem(mine(), f.itemId));
        assertEquals(before, storedFileCount());
    }

    @Test
    void nineImagesAtTheCountBoundaryAreAccepted() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        var request = ownApplication(f);
        for (int i = 0; i < 9; i++) request.file(new MockMultipartFile("images", i + ".png", "image/png", image("png")));
        long id = read(mvc.perform(request).andExpect(status().isCreated())).path("id").asLong();
        mvc.perform(get("/api/after-sales/{id}/images/8", id).cookie(owner)).andExpect(status().isOk());
        mvc.perform(get("/api/after-sales/{id}/images/9", id).cookie(owner)).andExpect(status().isNotFound());
    }

    @Test
    void exactFiveMiBImageIsAcceptedButOneByteOverDoesNotPersist() throws Exception {
        Fixture f = fixture("completed", ProductStatus.active, 5);
        long before = storedFileCount();
        byte[] oversized = Arrays.copyOf(image("png"), MAX_IMAGE + 1);
        mvc.perform(ownApplication(f)
                .file(new MockMultipartFile("images", "over.png", "image/png", oversized)))
                .andExpect(status().isBadRequest());
        assertEquals(before, storedFileCount());
        byte[] boundary = Arrays.copyOf(image("png"), MAX_IMAGE);
        long id = read(mvc.perform(ownApplication(f)
                        .file(new MockMultipartFile("images", "boundary.png", "image/png", boundary)))
                .andExpect(status().isCreated())).path("id").asLong();
        assertArrayEquals(boundary, mvc.perform(get("/api/after-sales/{id}/images/0", id).cookie(owner))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode create(Fixture f) throws Exception { return create(f, f.itemId); }

    private JsonNode create(Fixture f, long itemId) throws Exception {
        return read(mvc.perform(multipart("/api/after-sales").cookie(owner)
                        .param("orderId", Long.toString(f.orderId)).param("orderItemId", Long.toString(itemId))
                        .param("title", "收到商品后发现破损").param("description", "边缘有裂纹，请协商处理"))
                .andExpect(status().isCreated()));
    }

    private MockMultipartHttpServletRequestBuilder application(Fixture f) {
        var request = multipart("/api/after-sales");
        request.param("orderId", Long.toString(f.orderId))
                .param("orderItemId", Long.toString(f.itemId)).param("title", "商品有问题");
        return request;
    }

    private MockMultipartHttpServletRequestBuilder ownApplication(Fixture f) {
        var request = application(f);
        request.cookie(owner);
        return request;
    }

    private JsonNode action(long id, String verb) throws Exception {
        return read(mvc.perform(post("/api/admin/after-sales/{id}/{verb}", id, verb).cookie(seller))
                .andExpect(status().isOk()));
    }

    private JsonNode mine() throws Exception {
        return read(mvc.perform(get("/api/after-sales").cookie(owner)).andExpect(status().isOk())).path("items");
    }

    private JsonNode find(JsonNode items, long id) {
        JsonNode found = findOrNull(items, id);
        assertNotNull(found, "列表中应保留售后单 " + id);
        return found;
    }

    private JsonNode findOrNull(JsonNode items, long id) {
        for (JsonNode item : items) if (item.path("id").asLong() == id) return item;
        return null;
    }

    private long countForItem(JsonNode items, long itemId) {
        long count = 0;
        for (JsonNode item : items) if (item.path("orderItemId").asLong() == itemId) count++;
        return count;
    }

    private long storedFileCount() throws IOException {
        try (var stream = Files.walk(UPLOADS)) { return stream.filter(Files::isRegularFile).count(); }
    }

    private JsonNode read(ResultActions response) throws Exception {
        return mapper.readTree(response.andReturn().getResponse().getContentAsByteArray());
    }

    private long stock(long productId) { return products.findById(productId).orElseThrow().getStock(); }

    private Cookie register(String username) throws Exception {
        var body = mapper.createObjectNode().put("username", username).put("password", "testpass123").put("phone", "13800000000");
        mvc.perform(post("/api/customer/register").contentType("application/json").content(body.toString()))
                .andExpect(status().isCreated());
        Cookie cookie = mvc.perform(post("/api/customer/login").contentType("application/json").content(body.toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("customer_session");
        assertNotNull(cookie);
        return cookie;
    }

    private byte[] image(String format) throws IOException {
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB), format, out));
        return out.toByteArray();
    }

    private Fixture fixture(String state, ProductStatus productState, long stock) {
        String now = Instant.now().toString();
        ProductEntity selected = product("售后马克杯", stock, productState, now);
        ProductEntity second = product("未申请售后的笔记本", 7, ProductStatus.active, now);
        OrderEntity order = new OrderEntity();
        order.setCustomerId(ownerId);
        order.setStatus(OrderStatus.of(state));
        order.setCreatedAt(now);
        order.setTotalCents(4300);
        order.setPayChannel(PayChannel.alipay);
        order.setAddressSnapshot("测试收货地址");
        order.setShippedAt(now);
        order.setTrackingNo("SF-TEST-AFTERSALE");
        order.setShipCompany(ShipCompany.sf);
        order = orders.saveAndFlush(order);
        OrderItemEntity selectedLine = line(order.getId(), selected, 1100, 2);
        OrderItemEntity secondLine = line(order.getId(), second, 700, 3);
        return new Fixture(order.getId(), selectedLine.getId(), secondLine.getId(), selected.getId(), second.getId(), 2200);
    }

    private ProductEntity product(String name, long stock, ProductStatus state, String createdAt) {
        ProductEntity p = new ProductEntity();
        p.setName(name); p.setDescription(""); p.setDescriptionText(""); p.setImagesJson("[]");
        p.setImage(""); p.setPriceCents(1100); p.setStock(stock); p.setCategoryId(leafId);
        p.setCreatedAt(createdAt); p.setStatus(state);
        if (state != ProductStatus.active) p.setOfflineAt(createdAt);
        return products.saveAndFlush(p);
    }

    private OrderItemEntity line(long orderId, ProductEntity p, long cents, int quantity) {
        OrderItemEntity item = new OrderItemEntity();
        item.setOrderId(orderId); item.setProductId(p.getId()); item.setProductName(p.getName());
        item.setUnitPriceCents(cents); item.setQuantity(quantity);
        return orderItems.saveAndFlush(item);
    }

    private record Fixture(long orderId, long itemId, long otherItemId, long productId, long otherProductId, long refundCents) { }
}
