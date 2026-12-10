package com.coursewise.shopping.catalog;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 已登录客户浏览去重仓储（FR-X-01）。 */
public interface ProductViewDedupRepository extends JpaRepository<ProductViewDedupEntity, Long> {
    Optional<ProductViewDedupEntity> findByCustomerIdAndProductId(Long customerId, Long productId);
}
