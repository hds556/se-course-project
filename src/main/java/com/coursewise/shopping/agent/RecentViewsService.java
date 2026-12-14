package com.coursewise.shopping.agent;

import com.coursewise.shopping.catalog.ProductViewDedupEntity;
import com.coursewise.shopping.catalog.ProductViewDedupRepository;
import com.coursewise.shopping.customer.CustomerEmails;
import com.coursewise.shopping.domain.CustomerEntity;
import com.coursewise.shopping.domain.ProductEntity;
import com.coursewise.shopping.repository.CustomerRepository;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * C 的 #14343 最近浏览记录：按买家邮箱列出其最近浏览过的商品。
 *
 * <p>数据来源直接复用开发 D 的浏览去重表 {@code product_view_dedup}——同一客户对同一商品
 * 只保留一条带 {@code last_viewed_at} 的记录，按时间倒序即为最近浏览顺序，因此<strong>不新增表、
 * 不重复计数</strong>。商品视图统一走 {@link AgentProductFeed#view}（商品唯一事实来源，BR-78），
 * 已下架/售罄商品按协议口径过滤，与 feed 完全一致。
 *
 * <p>买家身份沿用协议购物车的 {@code buyer.email} 口径：无法匹配到客户时返回空列表而不是报错，
 * 避免暴露「该邮箱是否已注册」这一信息。
 */
@Service
public class RecentViewsService {
    /** 协议默认与上限，避免单条响应无限膨胀（与 feed 的分页上限口径一致）。 */
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    /** 买家端「最近浏览」固定展示条数（FR-X-02 规则 2 / AC-X-03）。 */
    private static final int BUYER_LIMIT = 20;

    private final ProductViewDedupRepository dedup;
    private final CustomerRepository customers;
    private final ProductRepository products;
    private final AgentProductFeed feed;
    private final ObjectMapper mapper;

    public RecentViewsService(ProductViewDedupRepository dedup, CustomerRepository customers,
                              ProductRepository products, AgentProductFeed feed, ObjectMapper mapper) {
        this.dedup = dedup;
        this.customers = customers;
        this.products = products;
        this.feed = feed;
        this.mapper = mapper;
    }

    /**
     * @param rawEmail 买家邮箱（规范化后匹配客户）
     * @param rawLimit 期望条数；空/非法回落到默认，超过上限收敛为上限
     */
    public ObjectNode recent(String rawEmail, Integer rawLimit) {
        String email;
        try { email = CustomerEmails.normalize(rawEmail); }
        catch (IllegalArgumentException e) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, e.getMessage(), "query.email");
        }
        if (email == null) throw new AgentException(AgentErrorCode.INVALID_PARAMS, "缺少 email 查询参数", "query.email");

        int limit = rawLimit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(rawLimit, MAX_LIMIT));
        ObjectNode result = mapper.createObjectNode();
        result.put("email", email);
        ArrayNode items = result.putArray("items");

        CustomerEntity customer = customers.findByEmail(email).orElse(null);
        if (customer == null) {
            result.put("total", 0);
            return result;
        }
        List<ProductViewDedupEntity> rows = dedup.findByCustomerIdOrderByLastViewedAtDesc(
                customer.getId(), PageRequest.of(0, limit));
        for (ProductViewDedupEntity row : rows) {
            ProductEntity product = products.findById(row.getProductId()).orElse(null);
            // 只返回仍然在售且有货的商品；最近浏览按用户实际浏览口径，不以「是否已归类」过滤
            if (product == null || !product.isBuyable() || product.getStock() == null || product.getStock() <= 0) continue;
            ObjectNode view = feed.view(product);
            view.put("last_viewed_at", row.getLastViewedAt());
            items.add(view);
        }
        result.put("total", items.size());
        return result;
    }

    /**
     * 买家端「最近浏览」（FR-X-02）：由 customer_session 解析出的客户 ID 取最近 20 条。
     *
     * <p>与协议侧 {@link #recent(String, Integer)} 共用同一张去重表和同一套商品视图（BR-78），
     * 区别只在身份与展示口径：身份用登录态而非 email；固定 20 条；下架/售罄商品保留并标记
     * {@code available=false} 供前端置灰，不再过滤。协议侧行为不受影响。
     */
    public ArrayNode recentForCustomer(long customerId) {
        ArrayNode items = mapper.createArrayNode();
        List<ProductViewDedupEntity> rows = dedup.findByCustomerIdOrderByLastViewedAtDesc(
                customerId, PageRequest.of(0, BUYER_LIMIT));
        for (ProductViewDedupEntity row : rows) {
            ProductEntity product = products.findById(row.getProductId()).orElse(null);
            if (product == null) continue;
            ObjectNode view = feed.view(product);
            boolean available = product.isBuyable() && product.getStock() != null && product.getStock() > 0;
            view.put("available", available);
            view.put("last_viewed_at", row.getLastViewedAt());
            items.add(view);
        }
        return items;
    }
}
