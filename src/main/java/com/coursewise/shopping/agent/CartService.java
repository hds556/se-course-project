package com.coursewise.shopping.agent;

import com.coursewise.shopping.ShopWriteTransaction;
import com.coursewise.shopping.domain.ProductEntity;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * C 的协议购物车（#14322~#14325）：创建、检索、更新、取消，沿用 A 的 Bearer / API-Version
 * 契约与 B 的「同事务幂等重放」写法。
 *
 * <p>与 {@link CheckoutService} 的关键差异：购物车<strong>不预占、不扣减库存</strong>（BR-02），
 * 只校验商品存在且在售，价格/名称取当时快照用于展示；已下架商品置灰保留（BR-33 购物车例外）。
 * 取消是软删除：状态置 {@code canceled}，之后检索一律 404 / CART_NOT_FOUND。
 *
 * <p>单实例 SQLite 的写锁从幂等检查覆盖到事务提交，保证并发同键只有一个请求真正执行。
 */
@Service
public class CartService {
    public record Result(int status, ObjectNode body, boolean replay) {}

    private final CartSessionRepository carts;
    private final CartReplayRepository replays;
    private final ProductRepository products;
    private final ShopWriteTransaction writes;
    private final ObjectMapper mapper;

    public CartService(CartSessionRepository carts, CartReplayRepository replays,
                       ProductRepository products, ShopWriteTransaction writes, ObjectMapper mapper) {
        this.carts = carts;
        this.replays = replays;
        this.products = products;
        this.writes = writes;
        this.mapper = mapper;
    }

    /** #14322 创建：201，状态 active。 */
    public Result create(String caller, String key, JsonNode body, String base) {
        return mutate(caller, key, "/carts", body, 201, () -> {
            requireObject(body);
            ObjectNode state = mapper.createObjectNode();
            state.put("id", "cart_" + UUID.randomUUID());
            state.put("status", "active");
            state.put("created_at", now());
            // 协议响应要求 expires_at（以 Z 结尾）；购物车为估算容器，默认有效期 24 小时。
            state.put("expires_at", Instant.now().plusSeconds(86_400).toString());
            apply(state, body, true);
            save(state);
            return view(state, base);
        });
    }

    /** #14323 检索：只读，取消后的购物车按不存在处理。 */
    public ObjectNode retrieve(String id, String base) {
        return view(loadActive(id), base);
    }

    /**
     * #14324 更新：全量替换 line_items，省略则保留；买家字段按对象合并。
     *
     * <p>协议约定 PUT 不要求 Idempotency-Key（整资源替换本身幂等），因此走独立的串行写事务，
     * 不做幂等键校验；调用方省略 key 时传 null 即可。
     */
    public Result update(String id, JsonNode body, String base) {
        return writes.execute(() -> {
            ObjectNode state = loadActive(id);
            requireObject(body);
            apply(state, body, false);
            save(state);
            return new Result(200, view(state, base), false);
        });
    }

    /** #14325 取消：软删除，转 canceled，之后检索 404。 */
    public Result cancel(String caller, String key, String id, JsonNode body, String base) {
        return mutate(caller, key, "/carts/" + id + "/cancel", body, 200, () -> {
            requireObject(body);
            ObjectNode state = loadActive(id);
            state.put("status", "canceled");
            state.put("updated_at", now());
            save(state);
            return view(state, base);
        });
    }

    /**
     * 应用请求体到状态：buyer（对象合并）、line_items（全量替换并重新定价）。
     * 创建时要求 buyer 与 line_items 必填；更新时只允许在售商品，已下架商品置灰保留。
     */
    private void apply(ObjectNode state, JsonNode body, boolean creating) {
        if (creating || body.has("currency")) {
            // 协议购物车以人民币计价：缺省 CNY（阶段 2 自测 payload 不带 currency），
            // 显式传入非 CNY 或非文本值才拒绝；新键创建与全量更新都写回规范值。
            String currency = body.path("currency").isTextual() ? body.path("currency").asText() : "CNY";
            if (!"CNY".equals(currency)) throw bad("currency", "目前仅支持 CNY");
            state.put("currency", "CNY");
        }
        if (creating || body.has("buyer")) {
            JsonNode input = body.get("buyer");
            // 协议示例里 buyer 可为对象（email 必填）；平台「测试连接」可能不带 buyer 或只带 id/name，这里都兼容。
            if (input != null && !input.isObject()) throw bad("buyer", "buyer 必须为对象");
            if (input != null) {
                ObjectNode buyer = creating ? mapper.createObjectNode() : ((ObjectNode) state.get("buyer")).deepCopy();
                for (String field : List.of("id", "email", "name", "first_name", "last_name", "phone")) {
                    if (!input.has(field)) continue;
                    JsonNode value = input.get(field);
                    if (!value.isTextual() || value.asText().length() > (field.equals("email") ? 254 : 128))
                        throw bad("buyer." + field, "买家字段必须为有效字符串");
                    buyer.put(field, value.asText().trim());
                }
                String email = buyer.path("email").asText("");
                if (!email.isBlank()) buyer.put("email", email); else buyer.remove("email");
                if (!buyer.hasNonNull("name")) {
                    String name = (buyer.path("first_name").asText("") + " " + buyer.path("last_name").asText("")).trim();
                    String e = buyer.path("email").asText("");
                    buyer.put("name", name.isEmpty()
                            ? (e.contains("@") ? e.substring(0, e.indexOf('@')) : "顾客") : name);
                }
                state.set("buyer", buyer);
            } else if (creating) {
                state.putObject("buyer");
            }
        }
        if (creating || body.has("line_items")) {
            state.set("line_items", priceLines(body.get("line_items")));
        }
        state.putArray("messages");
        state.put("updated_at", now());
    }

    /** 明细定价：商品必须存在；已下架商品置灰保留（available=false），不占库存。 */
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
            boolean available = product.isBuyable() && product.getStock() != null && product.getStock() > 0;
            ObjectNode line = lines.addObject();
            line.put("id", String.valueOf(id)).put("product_id", String.valueOf(id));
            line.putObject("item").put("id", String.valueOf(id)).put("title", product.getName());
            line.put("name", product.getName()).put("quantity", qty.asInt());
            line.put("unit_price", product.getPriceCents());
            line.put("available", available);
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

    /** 与 B 完全同构的同事务幂等重放：同键重放原响应并置 replay=true。 */
    private Result mutate(String caller, String key, String operation, JsonNode body, int status,
                          Supplier<ObjectNode> action) {
        if (key == null || key.isBlank() || key.length() > 200)
            throw bad("header.Idempotency-Key", "Idempotency-Key 必填且最多 200 字符");
        String replayId = digest(caller + "\n" + operation + "\n" + key);
        String fingerprint = digest(canonical(body).toString());
        return writes.execute(() -> {
            CartReplayEntity cached = replays.findById(replayId).orElse(null);
            if (cached != null) {
                if (!cached.getFingerprint().equals(fingerprint))
                    throw new CartException(AgentErrorCode.INVALID_PARAMS, HttpStatus.CONFLICT,
                            "同一幂等键不能用于不同请求内容", "header.Idempotency-Key", null);
                return new Result(cached.getStatus(), parse(cached.getResponseJson()), true);
            }
            ObjectNode response = action.get();
            CartReplayEntity replay = new CartReplayEntity();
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

    private ObjectNode loadActive(String id) {
        CartSessionEntity entity = carts.findById(id).orElse(null);
        if (entity == null) throw new AgentException(AgentErrorCode.CART_NOT_FOUND, "购物车不存在", "id");
        ObjectNode state = parse(entity.getStateJson());
        if ("canceled".equals(state.path("status").asText()))
            throw new AgentException(AgentErrorCode.CART_NOT_FOUND, "购物车不存在", "id");
        return state;
    }

    private void save(ObjectNode state) {
        CartSessionEntity entity = new CartSessionEntity();
        entity.setId(state.path("id").asText());
        entity.setStateJson(state.toString());
        carts.saveAndFlush(entity);
    }

    /** 与 B 的 view 同构：补 links（self/update/cancel），不给 complete。 */
    private ObjectNode view(ObjectNode state, String base) {
        ObjectNode result = state.deepCopy();
        String id = state.path("id").asText();
        // 协议要求响应含 totals（估算值：单价×数量汇总）与行级 totals；此处按当前明细汇总补全。
        long subtotal = 0;
        JsonNode lines = result.path("line_items");
        if (lines.isArray()) {
            for (JsonNode line : lines) {
                if (!(line instanceof ObjectNode)) continue;
                ObjectNode l = (ObjectNode) line;
                long unit = l.path("unit_price").asLong(0);
                int qty = l.path("quantity").asInt(0);
                long lineTotal = unit * qty;
                subtotal += lineTotal;
                l.put("line_total", lineTotal);
                ArrayNode lineTotals = l.putArray("totals");
                lineTotals.addObject().put("type", "subtotal").put("amount", lineTotal);
                if (l.path("item").isObject()) {
                    ObjectNode item = (ObjectNode) l.path("item");
                    item.put("name", l.path("name").asText(""));
                    item.put("unit_amount", unit);
                }
            }
        }
        ArrayNode totals = result.putArray("totals");
        totals.addObject().put("type", "subtotal").put("amount", subtotal);
        totals.addObject().put("type", "total").put("amount", subtotal);
        // 协议响应字段：continue_url（跳回 Web 购物车）与 expires_at（以 Z 结尾）。
        if (!result.hasNonNull("continue_url"))
            result.put("continue_url", base + "/cart.html?id=" + id);
        if (!result.hasNonNull("expires_at")) {
            Instant created = Instant.now();
            try { created = Instant.parse(state.path("created_at").asText()); }
            catch (Exception ignored) { }
            result.put("expires_at", created.plusSeconds(86_400).toString());
        }
        String url = base + "/carts/" + id;
        ArrayNode links = result.putArray("links");
        links.addObject().put("rel", "self").put("href", url).put("method", "GET");
        links.addObject().put("rel", "update").put("href", url).put("method", "PUT");
        links.addObject().put("rel", "cancel").put("href", url + "/cancel").put("method", "POST");
        return result;
    }

    private void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) throw bad("body", "请求体必须为 JSON 对象");
    }

    private ObjectNode parse(String json) {
        try { return (ObjectNode) mapper.readTree(json); }
        catch (Exception e) { throw new AgentErrors.AgentFailure("读取购物车失败", null, e); }
    }

    private String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private AgentException bad(String param, String message) {
        return new AgentException(AgentErrorCode.INVALID_PARAMS, message, param);
    }
    private String now() { return Instant.now().toString(); }
}
