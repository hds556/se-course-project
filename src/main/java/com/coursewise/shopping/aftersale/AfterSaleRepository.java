package com.coursewise.shopping.aftersale;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

interface AfterSaleRepository extends JpaRepository<AfterSaleRequest, Long> {
    List<AfterSaleRequest> findAllByOrderByCreatedAtDescIdDesc();
    List<AfterSaleRequest> findAllByCustomerIdOrderByCreatedAtDescIdDesc(long customerId);
    Optional<AfterSaleRequest> findByIdAndCustomerId(long id, long customerId);
    boolean existsByOrderItemIdAndPendingSlot(long orderItemId, int pendingSlot);
}
