package com.coursewise.shopping.agent;

import com.coursewise.shopping.ShopWriteTransaction;
import com.coursewise.shopping.customer.CustomerEmails;
import com.coursewise.shopping.domain.*;
import com.coursewise.shopping.repository.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** #14326~14329。单实例 SQLite 的写锁覆盖幂等检查至事务提交。 */
@Service
public class CheckoutService {
    public record Result(int status, ObjectNode body, boolean replay) {}

    private final CheckoutSessionRepository sessions;
    private final CheckoutReplayRepository replays;
    private final ProductRepository products;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final CustomerRepository customers;
    private final ShopWriteTransaction writes;
    private final ObjectMapper mapper;

    public CheckoutService(CheckoutSessionRepository sessions, CheckoutReplayRepository replays,
                           ProductRepository products, OrderRepository orders, OrderItemRepository orderItems,
                           CustomerRepository customers, ShopWriteTransaction writes, ObjectMapper mapper) {
        this.sessions = sessions;
        this.replays = replays;
        this.products = products;
        this.orders = orders;
        this.orderItems = orderItems;
        this.customers = customers;
        this.writes = writes;
        this.mapper = mapper;
    }

    public Result create(String caller, String key, JsonNode body, String base) {
        return mutate(caller, key, "/checkout_sessions", body, 201, () -> {
            requireObject(body);
            ObjectNode state = mapper.createObjectNode();
            state.put("id", "cs_" + UUID.randomUUID());
            state.put("status", "in_progress");
            state.put("created_at", now());
            apply(state, body, true);
            save(state);
            return view(state, base);
        });
    }

    @Transactional(readOnly = true)
    public ObjectNode retrieve(String id, String base) { return view(load(id), base); }

    public Result update(String caller, String key, String id, JsonNode body, String base) {
        return mutate(caller, key, "/checkout_sessions/" + id, body, 200, () -> {
            ObjectNode state = load(id);
            requireInProgress(state, base);
            requireObject(body);
            apply(state, body, false);
            save(state);
            return view(state, base);
        });
    }

    public Result cancel(String caller, String key, String id, JsonNode body, String base) {
        return mutate(caller, key, "/checkout_sessions/" + id + "/cancel", body, 200, () -> {
            requireObject(body);
            ObjectNode state = load(id);
            requireInProgress(state, base);
            state.put("status", "canceled");
            state.put("updated_at", now());
            save(state);
            return view(state, base);
        });
    }

    public Result complete(String caller, String key, String id, JsonNode body, String base) {
        return mutate(caller, key, "/checkout_sessions/" + id + "/complete", body, 200, () -> {
            requireObject(body);
            ObjectNode state = load(id);
            if ("completed".equals(state.path("status").asText())) {
                // S3：同一会话重复 complete 返回 409 ORDER_ALREADY_EXISTS，但响应里带上原订单
                // （order.id / checkout_session_id / permalink_url），方便平台智能体幂等续接。
                ObjectNode view = view(state, base);
                throw new CheckoutException(AgentErrorCode.ORDER_ALREADY_EXISTS, HttpStatus.CONFLICT,
                        "该会话已生成订单", "id", view);
            }
            requireInProgress(state, base);
            applyBuyerAndAddress(state, body);
            // H1：complete 时买家手机号为必填项（买家身份锚点）；缺失/空白 → 400 INVALID_PARAMS，param=$.buyer.phone
            String completePhone = state.path("buyer").path("phone").asText("").trim();
            if (completePhone.isEmpty())
                throw bad("$.buyer.phone", "买家手机号为必填项");
            ArrayNode lines = (ArrayNode) state.get("line_items");
            // 全部校验通过才开始扣减；条件更新失败也会回滚前面已扣的明细。
            for (int i = 0; i < lines.size(); i++) {
                JsonNode line = lines.get(i);
                ProductEntity product = products.findById(line.path("product_id").asLong()).orElse(null);
                if (product == null || product.getStatus() == ProductStatus.withdrawn) {
                    throw new AgentException(AgentErrorCode.PRODUCT_NOT_FOUND, "商品不存在或已下架",
                            "line_items[" + i + "].product_id");
                }
                if (!product.isBuyable() || product.getStock() == null
                        || product.getStock() < line.path("quantity").asInt()) {
                    throw stock(i);
                }
            }
            for (int i = 0; i < lines.size(); i++) {
                JsonNode line = lines.get(i);
                if (products.deductStock(line.path("product_id").asLong(), line.path("quantity").asInt(), now()) != 1)
                    throw stock(i);
            }
            CustomerEntity customer = buyerCustomer(state.path("buyer"));
            OrderEntity order = new OrderEntity();
            order.setCheckoutSessionId(id);
            order.setCustomerId(customer.getId());
            order.setStatus(OrderStatus.placed);
            order.setTotalCents(totalOf(lines));
            order.setCreatedAt(now());
            order.setAddressSnapshot(addressText(state.get("fulfillment_address")));
            orders.saveAndFlush(order);
            for (JsonNode line : lines) {
                OrderItemEntity item = new OrderItemEntity();
                item.setOrderId(order.getId());
                item.setProductId(line.path("product_id").asLong());
                item.setProductName(line.path("name").asText());
                item.setUnitPriceCents(line.path("unit_price").asLong());
                item.setQuantity(line.path("quantity").asInt());
                orderItems.saveAndFlush(item);
            }
            state.put("status", "completed");
            state.put("updated_at", now());
            state.putObject("order").put("id", order.getId()).put("checkout_session_id", id);
            save(state);
            return view(state, base);
        });
    }

    private CustomerEntity buyerCustomer(JsonNode buyer) {
        String email = buyer.path("email").asText("").trim();
        if (email.isEmpty()) email = null;
        String phone = buyer.path("phone").asText("").trim();
        String nickname = buyer.path("name").asText("").trim();
        // H2：买家身份以手机号为归属依据（平台要求「按 phone 匹配客户」），
        // 不再按 email 匹配；新建兜底客户时把 phone 写入，而不是留空。
        // 兜底：历史上按 email 建过客户（phone 为空）的，按手机号查不到时再按 email 认领，
        // 把 phone 补上，避免同一买家因为老数据分叉成两个账户 / 撞 email 唯一约束。
        final String lookupEmail = email;
        final String fallbackName = nickname.isEmpty()
                ? (lookupEmail != null && lookupEmail.contains("@")
                        ? lookupEmail.substring(0, lookupEmail.indexOf('@')) : "顾客")
                : nickname;
        return customers.findByPhone(phone)
                .or(() -> lookupEmail == null ? Optional.empty() : customers.findByEmail(lookupEmail).map(existing -> {
                    existing.setPhone(phone);
                    return customers.saveAndFlush(existing);
                }))
                .orElseGet(() -> {
                    CustomerEntity customer = new CustomerEntity();
                    customer.setUsername("agent_" + UUID.randomUUID());
                    customer.setNickname(fallbackName);
                    customer.setEmail(lookupEmail);
                    customer.setPasswordHash("");
                    customer.setPhone(phone);
                    customer.setPendingClaim(true);
                    customer.setRegisteredAt(now());
                    return customers.saveAndFlush(customer);
                });
    }

    /** update 的 line_items 为完整替换数组；省略则保留，买家字段按对象合并。 */
    private void apply(ObjectNode state, JsonNode body, boolean creating) {
        if (creating || body.has("currency")) {
            // 协议示例固定传 CNY；缺省时同样按 CNY 处理（与 CartService 一致）。
            String currency = body.path("currency").isTextual() ? body.path("currency").asText().trim() : "CNY";
            if (body.has("currency") && !"CNY".equals(currency))
                throw bad("currency", "目前仅支持 CNY");
            state.put("currency", "CNY");
        }
        if (creating) state.putObject("buyer");
        applyBuyerAndAddress(state, body);
        JsonNode inputLines = body.has("line_items") ? body.get("line_items") : state.get("line_items");
        ArrayNode lines = priceLines(inputLines);
        state.set("line_items", lines);
        long total = totalOf(lines);
        ArrayNode totals = state.putArray("totals");
        totals.addObject().put("type", "subtotal").put("amount", total);
        totals.addObject().put("type", "total").put("amount", total);
        state.putArray("messages");
        state.put("updated_at", now());
    }

    private void applyBuyerAndAddress(ObjectNode state, JsonNode body) {
        if (body.has("buyer")) {
            JsonNode input = body.get("buyer");
            if (!input.isObject()) throw bad("buyer", "buyer 必须为对象");
            ObjectNode buyer = state.path("buyer") instanceof ObjectNode current
                    ? current.deepCopy() : mapper.createObjectNode();
            // 只保存订单所需字段，不接收支付凭据等无关敏感数据。
            for (String field : List.of("id", "email", "name", "first_name", "last_name", "phone")) {
                if (!input.has(field)) continue;
                JsonNode value = input.get(field);
                if (!value.isTextual() || value.asText().length() > (field.equals("email") ? 254 : 128))
                    throw bad("buyer." + field, "买家字段必须为有效字符串");
                buyer.put(field, value.asText().trim());
            }
            // 邮箱可选（协议示例 buyer 可只有 id/name）；给了就必须是合法邮箱格式。
            String rawEmail = buyer.path("email").asText("");
            if (!rawEmail.isBlank()) {
                String email;
                try { email = CustomerEmails.normalize(rawEmail); }
                catch (IllegalArgumentException e) { throw bad("buyer.email", e.getMessage()); }
                buyer.put("email", email);
            } else {
                buyer.remove("email");
            }
            // 手机号在 create/update 阶段可选，complete 时必填（H1，见 complete()）。
            String buyerPhone = buyer.path("phone").asText("").trim();
            if (buyerPhone.length() > 20)
                throw bad("buyer.phone", "买家手机号最多 20 位");
            if (buyerPhone.isEmpty()) buyer.remove("phone");
            if (!buyer.hasNonNull("name")) {
                String name = (buyer.path("first_name").asText("") + " " + buyer.path("last_name").asText("")).trim();
                String email = buyer.path("email").asText("");
                buyer.put("name", name.isEmpty()
                        ? (email.contains("@") ? email.substring(0, email.indexOf('@')) : "顾客")
                        : name);
            }
            if (buyer.path("name").asText().length() > 128) throw bad("buyer.name", "买家昵称不能超过 128 字符");
            state.set("buyer", buyer);
        }
        JsonNode address = body.has("shipping_address") ? body.get("shipping_address") : body.get("fulfillment_address");
        if (address != null) {
            addressText(address); // 预先验证，避免 complete 扣库存后才发现地址非法。
            state.set("fulfillment_address", address.deepCopy());
        }
    }

    private ArrayNode priceLines(JsonNode input) {
        if (input == null || !input.isArray() || input.isEmpty() || input.size() > 200)
            throw bad("line_items", "请提供 1 至 200 条商品明细");
        ArrayNode lines = mapper.createArrayNode();
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < input.size(); i++) {
            JsonNode row = input.get(i);
            String param = "line_items[" + i + "]";
            if (!row.isObject()) throw bad(param, "明细必须为对象");
            JsonNode productId = row.has("product_id") ? row.get("product_id")
                    : row.has("item") ? row.path("item").path("id") : row.path("id");
            long id = productId(productId, param + ".product_id");
            if (!seen.add(id)) throw bad(param + ".product_id", "同一商品请合并数量后提交");
            JsonNode qty = row.path("quantity");
            if (!qty.isIntegralNumber() || !qty.canConvertToInt() || qty.asInt() < 1)
                throw bad(param + ".quantity", "数量必须为 1 至 2147483647 的整数");
            ProductEntity product = products.findById(id).orElseThrow(() ->
                    new AgentException(AgentErrorCode.PRODUCT_NOT_FOUND, "商品不存在", param + ".product_id"));
            if (product.getStatus() != ProductStatus.active && product.getStatus() != ProductStatus.depleted)
                throw new AgentException(AgentErrorCode.PRODUCT_NOT_FOUND, "商品已下架", param + ".product_id");
            long amount;
            try { amount = Math.multiplyExact(product.getPriceCents(), (long) qty.asInt()); }
            catch (ArithmeticException e) { throw bad(param + ".quantity", "明细金额超出系统范围"); }
            if (product.getPriceCents() <= 0) throw bad(param + ".product_id", "商品价格无效");
            ObjectNode line = lines.addObject();
            line.put("id", String.valueOf(id)).put("product_id", String.valueOf(id));
            line.putObject("item").put("id", String.valueOf(id)).put("title", product.getName());
            line.put("name", product.getName()).put("quantity", qty.asInt());
            line.put("unit_price", product.getPriceCents()).put("line_total", amount);
        }
        return lines;
    }

    private long productId(JsonNode value, String param) {
        try {
            if (value.isIntegralNumber() && value.canConvertToLong() && value.asLong() > 0) return value.asLong();
            if (value.isTextual() && value.asText().matches("[1-9][0-9]{0,18}")) return Long.parseLong(value.asText());
        } catch (NumberFormatException ignored) { }
        throw bad(param, "商品编号必须为正整数或正整数字符串");
    }

    private long totalOf(ArrayNode lines) {
        long total = 0;
        try {
            for (JsonNode line : lines) total = Math.addExact(total, line.path("line_total").asLong());
        } catch (ArithmeticException e) { throw bad("line_items", "总金额超出系统范围"); }
        return total;
    }

    private String addressText(JsonNode address) {
        if (address == null || address.isNull()) return null;
        String text;
        if (address.isTextual()) text = address.asText().trim();
        else if (address.isObject()) {
            List<String> parts = new ArrayList<>();
            address.fields().forEachRemaining(entry -> {
                if (!entry.getValue().isTextual()) throw bad("fulfillment_address." + entry.getKey(), "地址字段必须为字符串");
                String value = entry.getValue().asText().trim();
                if (!value.isEmpty()) parts.add(value);
            });
            text = String.join(" ", parts);
        } else throw bad("fulfillment_address", "地址必须为字符串、对象或 null");
        if (text.length() > 200) throw bad("fulfillment_address", "地址最多 200 字符");
        return text.isEmpty() ? null : text;
    }

    private Result mutate(String caller, String key, String operation, JsonNode body, int status,
                          Supplier<ObjectNode> action) {
        if (key == null || key.isBlank() || key.length() > 200)
            throw bad("header.Idempotency-Key", "Idempotency-Key 必填且最多 200 字符");
        String replayId = digest(caller + "\n" + operation + "\n" + key);
        String fingerprint = digest(canonical(body).toString());
        return writes.execute(() -> {
            CheckoutReplayEntity cached = replays.findById(replayId).orElse(null);
            if (cached != null) {
                if (!cached.getFingerprint().equals(fingerprint))
                    throw new CheckoutException(AgentErrorCode.INVALID_PARAMS, HttpStatus.CONFLICT,
                            "同一幂等键不能用于不同请求内容", "header.Idempotency-Key", null);
                return new Result(cached.getStatus(), protocolFields(parse(cached.getResponseJson())), true);
            }
            ObjectNode response = action.get();
            CheckoutReplayEntity replay = new CheckoutReplayEntity();
            replay.setId(replayId);
            replay.setFingerprint(fingerprint);
            replay.setStatus(status);
            replay.setResponseJson(response.toString());
            replays.saveAndFlush(replay);
            return new Result(status, response, false);
        });
    }

    private JsonNode canonical(JsonNode value) {
        if (value == null) return NullNode.instance;
        if (value.isObject()) {
            ObjectNode sorted = mapper.createObjectNode();
            TreeSet<String> fields = new TreeSet<>();
            value.fieldNames().forEachRemaining(fields::add);
            fields.forEach(field -> sorted.set(field, canonical(value.get(field))));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = mapper.createArrayNode();
            value.forEach(item -> array.add(canonical(item)));
            return array;
        }
        return value;
    }

    private ObjectNode load(String id) {
        return parse(sessions.findById(id).orElseThrow(() -> new AgentException(
                AgentErrorCode.SESSION_NOT_FOUND, "结算会话不存在", "id")).getStateJson());
    }

    private void save(ObjectNode state) {
        CheckoutSessionEntity entity = new CheckoutSessionEntity();
        entity.setId(state.path("id").asText());
        entity.setStateJson(state.toString());
        sessions.saveAndFlush(entity);
    }

    private ObjectNode view(ObjectNode state, String base) {
        ObjectNode result = state.deepCopy();
        String url = base + "/checkout_sessions/" + state.path("id").asText();
        ArrayNode links = result.putArray("links");
        links.addObject().put("rel", "self").put("href", url).put("method", "GET");
        links.addObject().put("rel", "complete").put("href", url + "/complete").put("method", "POST");
        if (result.has("order")) ((ObjectNode) result.get("order"))
                .put("permalink_url", base + "/orders.html?orderId=" + result.path("order").path("id").asLong());
        return protocolFields(result);
    }

    private ObjectNode protocolFields(ObjectNode response) {
        for (JsonNode value : response.path("totals")) {
            if (value instanceof ObjectNode total && total.path("type").isTextual() && !total.has("label"))
                total.put("label", total.path("type").asText());
        }
        if (response.path("order") instanceof ObjectNode order && order.path("id").isIntegralNumber())
            order.put("id", order.path("id").asText());
        return response;
    }

    private void requireInProgress(ObjectNode state, String base) {
        if (!"in_progress".equals(state.path("status").asText()))
            throw new CheckoutException(AgentErrorCode.INVALID_PARAMS, HttpStatus.METHOD_NOT_ALLOWED,
                    "仅 in_progress 会话可执行此操作", "status", view(state, base));
    }

    private void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) throw bad("body", "请求体必须为 JSON 对象");
    }

    private ObjectNode parse(String json) {
        try { return (ObjectNode) mapper.readTree(json); }
        catch (Exception e) { throw new AgentErrors.AgentFailure("读取结算会话失败", null, e); }
    }

    private String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private AgentException stock(int index) {
        return new AgentException(AgentErrorCode.STOCK_NOT_ENOUGH, "商品库存不足", "line_items[" + index + "].quantity");
    }
    private AgentException bad(String param, String message) { return new AgentException(AgentErrorCode.INVALID_PARAMS, message, param); }
    private String now() { return Instant.now().toString(); }
}
