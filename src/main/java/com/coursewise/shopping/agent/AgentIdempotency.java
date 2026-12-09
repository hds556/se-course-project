package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 智能体侧 POST 幂等基础能力（SRS BR-76 / IC-14）。
 *
 * <p>约定：
 * <ul>
 *   <li>所有 POST 必带 {@code Idempotency-Key}（UUID v4，≤255 字符），缺失或不合法 → 400 INVALID_PARAMS；</li>
 *   <li>同一 key 重复请求返回首次缓存响应，并带响应头 {@code Idempotent-Replayed: true}；</li>
 *   <li>缓存按「端点作用域 + key」区分，因此 Cart 与 Checkout 使用同一个 key 也不会互相串。</li>
 * </ul>
 *
 * <p><b>存储位置：</b>内存 {@link ConcurrentHashMap}，与项目既有的卖家 / 客户会话一致
 * （{@code ShoppingService.sessions}、{@code CustomerService.sessions} 同样存内存，重启即失效）。
 * 单实例 + 百条数据量的课程场景足够，且不引入额外表结构；若将来要集群部署，
 * 只需把 {@link #complete} / {@link #cached} 换成数据库或 Redis 实现，调用方无需改动。
 *
 * <p>为避免缓存无上限增长，超过 {@link #MAX_ENTRIES} 时按插入顺序淘汰最早的一批（近似 FIFO）。
 */
@Component
public class AgentIdempotency {

    /** 单实例常驻缓存上限；超过后淘汰最早的一半。 */
    private static final int MAX_ENTRIES = 5000;

    private final Map<String, Cached> store = new ConcurrentHashMap<>();
    private final ObjectMapper mapper;

    public AgentIdempotency(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 缓存的首次响应：状态码 + 响应体快照。 */
    public record Cached(int status, JsonNode body) {}

    /** 抢占结果：{@code executed=true} 表示本次是首次请求，应执行业务并回填结果。 */
    public record Outcome(Cached replayed, Reservation reservation) {
        public boolean isReplay() {
            return replayed != null;
        }
    }

    /** 占位句柄：首次请求执行完成后必须调用 {@link Reservation#complete} 或 {@link Reservation#release}。 */
    public final class Reservation {
        private final String key;

        private Reservation(String key) {
            this.key = key;
        }

        /** 首次请求成功（或业务性失败）时写入缓存，供后续同 key 请求重放。 */
        public void complete(int status, JsonNode body) {
            store.put(key, new Cached(status, body == null ? mapper.nullNode() : body.deepCopy()));
        }

        /** 首次请求执行抛异常时释放占位，允许调用方修正后重试（不缓存失败）。 */
        public void release() {
            store.remove(key);
        }
    }

    /**
     * 校验并抢占幂等键。
     *
     * @param scope 端点作用域，如 {@code "carts.create"}
     * @param rawKey 请求头 {@code Idempotency-Key} 原值
     */
    public Outcome claim(String scope, String rawKey) {
        String key = validate(rawKey);
        String cachingKey = scope + ":" + key;
        pruneIfNeeded();
        Reservation reservation = new Reservation(cachingKey);
        // compute 保证「判断是否已存在 + 占位」原子完成，并发同 key 只有一个请求能成为首次
        Cached[] holder = new Cached[1];
        store.compute(cachingKey, (k, existing) -> {
            if (existing != null) {
                holder[0] = existing;
                return existing;
            }
            holder[0] = null;
            return PLACEHOLDER;
        });
        boolean replay = holder[0] != null;
        return new Outcome(replay ? holder[0] : null, replay ? null : reservation);
    }

    /** 查询已缓存结果（不占位），供「已存在会话」类端点直接重放。 */
    public Cached cached(String scope, String rawKey) {
        String key = validate(rawKey);
        Cached cached = store.get(scope + ":" + key);
        return cached == PLACEHOLDER ? null : cached;
    }

    /** 仅在确认该 key 未被占用时直接写入最终响应（用于无需占位的场景）。 */
    public Cached putIfAbsent(String scope, String rawKey, int status, JsonNode body) {
        String key = validate(rawKey);
        Cached value = new Cached(status, body == null ? mapper.nullNode() : body.deepCopy());
        Cached previous = store.putIfAbsent(scope + ":" + key, value);
        return previous == PLACEHOLDER ? null : previous;
    }

    /**
     * 校验 key 格式：UUID v4、≤255 字符（BR-76）。
     *
     * @throws AgentException 400 / INVALID_PARAMS，param 指向 {@code header.Idempotency-Key}
     */
    public String validate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    "缺少 Idempotency-Key 请求头（须为 UUID v4）", "header.Idempotency-Key");
        }
        String key = rawKey.trim();
        if (key.length() > 255) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    "Idempotency-Key 长度不得超过 255 字符", "header.Idempotency-Key");
        }
        if (!isUuidV4(key)) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    "Idempotency-Key 必须为 UUID v4 格式", "header.Idempotency-Key");
        }
        return key;
    }

    private boolean isUuidV4(String value) {
        if (value.length() != 36) return false;
        try {
            UUID parsed = UUID.fromString(value);
            // version == 4 且 variant == 2（RFC 4122）
            return parsed.version() == 4 && parsed.variant() == 2
                    && parsed.toString().equalsIgnoreCase(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void pruneIfNeeded() {
        if (store.size() < MAX_ENTRIES) return;
        int target = MAX_ENTRIES / 2;
        Iterator<String> it = store.keySet().iterator();
        while (it.hasNext() && store.size() > target) {
            it.next();
            it.remove();
        }
    }

    /** 占位标记：区分「已被某请求占住但尚未完成」与「已完成可重放」。 */
    private static final Cached PLACEHOLDER = new Cached(-1, null);
}
