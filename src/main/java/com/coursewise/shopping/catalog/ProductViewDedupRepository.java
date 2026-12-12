package com.coursewise.shopping.catalog;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** 已登录客户浏览去重仓储（FR-X-01）。 */
public interface ProductViewDedupRepository extends JpaRepository<ProductViewDedupEntity, Long> {
    Optional<ProductViewDedupEntity> findByCustomerIdAndProductId(Long customerId, Long productId);

    /**
     * C 的 #14343 最近浏览记录：按客户取浏览记录，最近浏览优先。
     *
     * <p>复用 D 的去重表：同一客户对同一商品只保留一条 {@code last_viewed_at}，
     * 按该时间倒序即为「最近浏览」顺序，无需新增表。
     */
    List<ProductViewDedupEntity> findByCustomerIdOrderByLastViewedAtDesc(Long customerId, Pageable pageable);
}
