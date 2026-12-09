package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * #14321 / FR-A-02 / API-30：商品 feed {@code GET /api/agent/feed}。
 *
 * <p>规则（SRS §3.3 FR-A-02、BR-78 / BR-90 / BR-91 / BR-92）：
 * <ul>
 *   <li>要求 Bearer（BR-75），缺失或错误 → 401 UNAUTHORIZED；</li>
 *   <li>{@code page} 默认 1；{@code size} 默认 50、上限 100（传 101 被收敛为 100）；</li>
 *   <li>每项含 11 个字段，{@code price} 为整数分，{@code stock} 为当前可售库存；</li>
 *   <li>只输出在售且可售库存 &gt; 0 的商品，价格 / 库存 / 描述与系统真实数据一致。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/agent")
public class AgentFeedController {

    public static final String SCOPE = "agent.feed";

    private final AgentAuthService auth;
    private final AgentVersions versions;
    private final AgentProperties properties;
    private final AgentProductFeed feed;
    private final ObjectMapper mapper;

    public AgentFeedController(AgentAuthService auth, AgentVersions versions, AgentProperties properties,
                               AgentProductFeed feed, ObjectMapper mapper) {
        this.auth = auth;
        this.versions = versions;
        this.properties = properties;
        this.feed = feed;
        this.mapper = mapper;
    }

    @GetMapping(value = "/feed", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode feed(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestHeader(name = "API-Version", required = false) String apiVersion,
            // 用 String 接收再自行解析：Spring 的 int 转换失败会抛 MethodArgumentTypeMismatchException，
            // 那条路径由 Web 端的 ApiErrors 渲染成 {error}，不符合 BR-80。
            @RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size) {

        auth.requireAgent(authorization);
        versions.requireSupported(apiVersion);

        int safePage = parsePositive(page, "page", 1);
        int requestedSize = parsePositive(size, "size", properties.getFeedDefaultSize());
        // BR-91：size 上限 100。超出上限收敛为上限（而不是报错），与 SRS「被约束为上限 100」一致
        int safeSize = Math.min(requestedSize, properties.getFeedMaxSize());

        AgentProductFeed.Page found = feed.page(safePage, safeSize);

        ObjectNode result = mapper.createObjectNode();
        result.put("page", safePage);
        // 回显实际生效的 size（传 101 时即 100），让调用方能正确推算下一页
        result.put("size", safeSize);
        result.put("total", found.total());
        ArrayNode products = result.putArray("products");
        for (ProductEntity product : found.items()) {
            products.add(feed.view(product));
        }
        result.put("currency", "CNY");
        result.put("amount_unit", "cent");
        return result;
    }

    /** 分页参数：缺省取默认值；非整数或 &lt; 1 返回 400 / INVALID_PARAMS。 */
    private int parsePositive(String raw, String name, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    name + " 必须为整数", name);
        }
        if (value < 1) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, name + " 必须大于等于 1", name);
        }
        return value;
    }
}
