package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 智能体个性化商品推荐服务（#14344 / FR-X-03 / BR-X-05）：
 * <ul>
 *   <li>候选池严格来自 {@link AgentProductFeed#allDiscoverable()}，保证推荐的每件商品均真实在售且库存大于 0；</li>
 *   <li>推荐优先级：同类别高热度 → 同价位段（±30%）高热度 → 当前商品同类别其他商品，最多 3 个；</li>
 *   <li>咨询不存在或已停售商品时返回空列表，绝不编造商品 id。</li>
 * </ul>
 */
@Service
public class AgentRecommendationService {

    /** 推荐商品数量上限（FR-X-03 规则 1）。 */
    static final int MAX_RECOMMENDATIONS = 3;

    /** 同价位段判定：±30%（FR-X-03 规则 2）。 */
    static final double PRICE_BAND = 0.30d;

    private final AgentProductFeed feed;

    public AgentRecommendationService(AgentProductFeed feed) {
        this.feed = feed;
    }

    public boolean isDiscoverable(ProductEntity product) {
        return product != null && product.isBuyable() && product.getCategoryId() != null
                && product.getStock() != null && product.getStock() > 0;
    }

    public List<String> recommend(ProductEntity anchor, List<ProductEntity> relevant, boolean explicitProductMissing) {
        if (explicitProductMissing) {
            return List.of();
        }
        if (anchor != null && !isDiscoverable(anchor)) {
            return List.of();
        }

        Comparator<ProductEntity> byHot = Comparator
                .comparingLong(ProductEntity::getViewCount).reversed()
                .thenComparing(Comparator.comparingLong((ProductEntity p) -> p.getStock() == null ? 0L : p.getStock()).reversed())
                .thenComparing(ProductEntity::getId, Comparator.reverseOrder());

        Comparator<ProductEntity> byFallback = Comparator
                .comparingLong((ProductEntity p) -> p.getStock() == null ? 0L : p.getStock()).reversed()
                .thenComparing(ProductEntity::getId, Comparator.reverseOrder());

        Set<Long> picked = new LinkedHashSet<>();
        if (anchor == null) {
            if (relevant != null) {
                relevant.stream().filter(this::isDiscoverable)
                        .sorted(byHot)
                        .forEach(p -> picked.add(p.getId()));
            }
        } else {
            List<ProductEntity> pool = feed.allDiscoverable().stream()
                    .filter(p -> !Objects.equals(p.getId(), anchor.getId()))
                    .toList();
            Long categoryId = anchor.getCategoryId();
            long basePrice = anchor.getPriceCents();
            long low = (long) Math.floor(basePrice * (1.0d - PRICE_BAND));
            long high = (long) Math.ceil(basePrice * (1.0d + PRICE_BAND));

            // 1) 同类别高热度（浏览量 > 0，按浏览量降序）
            pool.stream()
                    .filter(p -> categoryId != null && categoryId.equals(p.getCategoryId()) && p.getViewCount() > 0)
                    .sorted(byHot)
                    .forEach(p -> picked.add(p.getId()));

            // 2) 同价位段（±30%）高热度（浏览量 > 0，按浏览量降序）
            pool.stream()
                    .filter(p -> (categoryId == null || !categoryId.equals(p.getCategoryId()))
                            && p.getPriceCents() >= low && p.getPriceCents() <= high
                            && p.getViewCount() > 0)
                    .sorted(byHot)
                    .forEach(p -> picked.add(p.getId()));

            // 3) 当前商品同类别其他商品（兜底）
            pool.stream()
                    .filter(p -> categoryId != null && categoryId.equals(p.getCategoryId()) && p.getViewCount() == 0)
                    .sorted(byFallback)
                    .forEach(p -> picked.add(p.getId()));
        }

        List<String> result = new ArrayList<>();
        for (Long id : picked) {
            if (result.size() >= MAX_RECOMMENDATIONS) break;
            result.add(String.valueOf(id));
        }
        return result;
    }
}
