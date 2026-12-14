package com.coursewise.shopping.catalog;

import com.coursewise.shopping.ShopWriteTransaction;
import com.coursewise.shopping.customer.CustomerService;
import com.coursewise.shopping.repository.ProductRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 商品浏览量去重与计数服务（#14342 / FR-X-01 / BR-X-01）：
 * <ul>
 *   <li>已登录客户：同一客户对同一商品 24 小时内只计一次（持久化在 {@code product_view_dedup} 表）；</li>
 *   <li>游客：按 {@code visitor_session} 会话计一次；</li>
 *   <li>仅统计成功打开的在售且有货商品详情，不修改商品 {@code version} 或库存状态。</li>
 * </ul>
 */
@Service
public class ProductViewService {
    private static final Duration CUSTOMER_DEDUP_WINDOW = Duration.ofHours(24);
    private static final int MAX_GUEST_SESSIONS = 10_000;
    private static final Pattern VALID_VISITOR_TOKEN = Pattern.compile("[a-zA-Z0-9-]{8,64}");

    private final ProductRepository products;
    private final ProductViewDedupRepository dedupRepo;
    private final CustomerService customerAuth;
    private final ShopWriteTransaction writes;
    private final Map<String, Set<Long>> guestViews = new ConcurrentHashMap<>();
    private volatile Clock clock = Clock.systemUTC();

    public ProductViewService(ProductRepository products, ProductViewDedupRepository dedupRepo,
                              CustomerService customerAuth, ShopWriteTransaction writes) {
        this.products = products;
        this.dedupRepo = dedupRepo;
        this.customerAuth = customerAuth;
        this.writes = writes;
    }

    public record ViewRecord(boolean incremented, String issuedVisitorSession) {}

    public ViewRecord recordBuyerView(long productId, String customerSession, String visitorSession) {
        Optional<Long> customerId = customerAuth.resolveCustomerId(customerSession);
        if (customerId.isPresent()) {
            boolean incremented = recordCustomerView(customerId.get(), productId);
            return new ViewRecord(incremented, null);
        }
        return recordGuestView(productId, visitorSession);
    }

    private boolean recordCustomerView(long customerId, long productId) {
        return writes.execute(() -> {
            Instant now = clock.instant();
            ProductViewDedupEntity existing = dedupRepo
                    .findByCustomerIdAndProductId(customerId, productId)
                    .orElse(null);
            if (existing != null && !isWindowExpired(existing.getLastViewedAt(), now)) {
                // FR-X-02 验收 2：重复浏览仍要把记录移到最前，浏览量 24h 内仍只加一次
                existing.setLastViewedAt(now.toString());
                dedupRepo.saveAndFlush(existing);
                return false;
            }
            ProductViewDedupEntity record = existing == null ? new ProductViewDedupEntity() : existing;
            record.setCustomerId(customerId);
            record.setProductId(productId);
            record.setLastViewedAt(now.toString());
            dedupRepo.saveAndFlush(record);
            return products.incrementViewCount(productId) == 1;
        });
    }

    private ViewRecord recordGuestView(long productId, String visitorSession) {
        boolean valid = visitorSession != null && VALID_VISITOR_TOKEN.matcher(visitorSession).matches();
        String activeVisitor = valid ? visitorSession : UUID.randomUUID().toString();
        String issued = valid ? null : activeVisitor;
        if (guestViews.size() >= MAX_GUEST_SESSIONS && !guestViews.containsKey(activeVisitor)) {
            guestViews.clear();
        }
        Set<Long> seen = guestViews.computeIfAbsent(activeVisitor, ignored -> ConcurrentHashMap.newKeySet());
        if (!seen.add(productId)) {
            return new ViewRecord(false, issued);
        }
        boolean incremented = writes.execute(() -> products.incrementViewCount(productId) == 1);
        if (!incremented) {
            seen.remove(productId);
        }
        return new ViewRecord(incremented, issued);
    }

    private boolean isWindowExpired(String lastViewedAt, Instant now) {
        try {
            return Duration.between(Instant.parse(lastViewedAt), now).compareTo(CUSTOMER_DEDUP_WINDOW) >= 0;
        } catch (DateTimeParseException | NullPointerException ignored) {
            return true;
        }
    }

    /** 供测试推进时间以验证 24 小时去重窗口，生产代码保持默认系统时钟。 */
    public void setClock(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 供测试清理内存中的游客会话记录。 */
    public void clearGuestViews() {
        guestViews.clear();
    }
}
