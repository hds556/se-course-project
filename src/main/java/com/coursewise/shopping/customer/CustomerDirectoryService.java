package com.coursewise.shopping.customer;

import com.coursewise.shopping.ShoppingService;
import com.coursewise.shopping.domain.CustomerEntity;
import com.coursewise.shopping.domain.OrderEntity;
import com.coursewise.shopping.domain.OrderItemEntity;
import com.coursewise.shopping.domain.OrderStatus;
import com.coursewise.shopping.repository.CustomerRepository;
import com.coursewise.shopping.repository.OrderItemRepository;
import com.coursewise.shopping.repository.OrderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 卖家端客户档案服务（FR-S-13 查看客户列表、FR-S-14 查看客户购买历史）。
 *
 * <p>卖家身份沿用 {@code ShoppingService.requireSession} 校验，与其他卖家接口
 * （{@code /api/admin/**}）共用同一套 {@code seller_session} 会话。
 *
 * <p>口径照《需求规格说明书 V5.0》（订单模型）：
 * <ul>
 *   <li>BR-22：全部客户 = 全部注册账号，注册即入列，与是否下单无关；不含未注册游客。</li>
 *   <li>FR-S-13：字段只有用户名、电话、收货地址、注册时间；不做账号编辑 / 禁用 / 删除、
 *       导出、搜索与筛选，故本类不提供任何写操作。</li>
 *   <li>FR-S-14：购买历史<b>从订单表取数</b>（DEF-01 修复）。升级 B 换订单模型后，
 *       本方法曾残留读意向表（{@code intent}）的旧实现，意向表自升级 B 起不再产生新记录，
 *       导致该接口恒返回空。现改为读 {@code orders} / {@code order_item}，与买家侧
 *       {@code /api/orders}（FR-C-10）同源，保证"卖家看到的购买历史 = 客户真实下的单"。</li>
 *   <li>FR-S-14：只含终态记录（交易完成 = 成功、已取消 = 失败）；在途订单不进历史。</li>
 *   <li>排序按下单时间倒序、支持翻页。</li>
 * </ul>
 */
@Service
public class CustomerDirectoryService {

    private final ObjectMapper mapper;
    private final CustomerRepository customers;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final ShoppingService auth;

    public CustomerDirectoryService(ObjectMapper mapper, CustomerRepository customers,
                                    OrderRepository orders, OrderItemRepository orderItems,
                                    ShoppingService auth) {
        this.mapper = mapper;
        this.customers = customers;
        this.orders = orders;
        this.orderItems = orderItems;
        this.auth = auth;
    }

    // ==================== FR-S-13 查看客户列表 ====================

    /**
     * 全部注册客户，按注册时间倒序（同时间用 id 倒序兜底），支持翻页。
     *
     * <p>排序放在内存里做而不是交给 SQL：{@code registered_at} 是 ISO-8601 字符串，
     * 毫秒为 0 时会少一段小数，交给数据库排序会让"同秒注册"的两条记录排错序；
     * 内存排序可以稳定地用 id 兜底。客户量在本项目规模下不需要担心性能。
     */
    @Transactional(readOnly = true)
    public ObjectNode list(String session, int page, int size) {
        auth.requireSession(session);
        List<CustomerEntity> all = new ArrayList<>(customers.findAll());
        all.sort(Comparator.comparing(CustomerEntity::getRegisteredAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(CustomerEntity::getId, Comparator.nullsLast(Comparator.reverseOrder())));

        int total = all.size();
        int[] bounds = bounds(total, page, size);
        ArrayNode items = mapper.createArrayNode();
        for (CustomerEntity customer : all.subList(bounds[2], bounds[3])) {
            ObjectNode item = mapper.createObjectNode();
            item.put("id", customer.getId());
            item.put("username", customer.getUsername());
            // 电话全量明文可见（FR-S-13 规则 4），约束只是不得向第三方泄露
            item.put("phone", customer.getPhone());
            // 未填写默认交易地点时显示"未设置"（验收标准 3），与买家端 /api/customer/me 的口径一致
            item.put("defaultPlace", customer.getDefaultPlace() == null ? "未设置" : customer.getDefaultPlace());
            item.put("registeredAt", customer.getRegisteredAt());
            items.add(item);
        }
        return pageNode(items, bounds[0], bounds[1], total);
    }

    // ==================== FR-S-14 查看客户购买历史 ====================

    /** 一行历史 = 订单 × 明细。局部 record，仅本方法装配排序键用。 */
    private record PurchaseRow(OrderEntity order, OrderItemEntity item) {
    }

    /**
     * 某客户的终态下单记录（DEF-01 修复：数据源由意向表迁至订单表）。
     *
     * <p>取数口径：该客户<b>终态订单</b>（交易完成 / 已取消）的全部商品明细，
     * 一条明细 = 一行历史。商品名取<b>下单快照</b>（BR-20：明细里的 {@code product_name}
     * 在下单时固化），比旧实现"查商品表当前名"更准确——卖家改名后历史仍是下单当时的名字。
     * 在途订单不进历史（沿用 FR-S-14"只含终态"口径）。
     *
     * <p>{@code closedAt} 恒为 {@code null}：订单只有下单时间一个时间戳（BR-19），
     * 取消不记时间、交易完成也不另记时间，前端将该列显示为"—"。字段保留是为兼容
     * 前端 {@code customer-purchases.js} 的既有渲染契约，避免为修复数据源连带改前端。
     */
    @Transactional(readOnly = true)
    public ObjectNode purchases(String session, long customerId, int page, int size) {
        auth.requireSession(session);
        CustomerEntity customer = customers.findById(customerId)
                .orElseThrow(() -> new CustomerException(HttpStatus.NOT_FOUND, null, "客户不存在"));

        // 1) 该客户的终态订单（仓储查询已按 created_at desc, id desc 排序）
        List<OrderEntity> terminal = new ArrayList<>(orders
                .findByCustomerIdOrderByCreatedAtDescIdDesc(customer.getId(), Pageable.unpaged())
                .getContent());
        terminal.removeIf(order -> !order.getStatus().isFinal());

        // 2) 批量装载这些订单的明细（避免逐单查询），展开成"一行 = 一条明细"
        List<Long> orderIds = terminal.stream().map(OrderEntity::getId).toList();
        List<OrderItemEntity> allItems = orderIds.isEmpty()
                ? List.of()
                : orderItems.findByOrderIdInOrderByIdAsc(orderIds);
        Map<Long, OrderEntity> byOrderId = new HashMap<>();
        for (OrderEntity order : terminal) {
            byOrderId.put(order.getId(), order);
        }
        List<PurchaseRow> rows = new ArrayList<>();
        for (OrderItemEntity item : allItems) {
            OrderEntity order = byOrderId.get(item.getOrderId());
            if (order != null) {
                rows.add(new PurchaseRow(order, item));
            }
        }
        // 3) 行级排序：下单时间倒序（同单内按明细 id 升序，展示稳定）
        rows.sort(Comparator
                .comparing((PurchaseRow row) -> row.order().getCreatedAt(),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(row -> row.order().getId(), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(row -> row.item().getId()));

        int total = rows.size();
        int[] bounds = bounds(total, page, size);
        ArrayNode items = mapper.createArrayNode();
        for (PurchaseRow row : rows.subList(bounds[2], bounds[3])) {
            OrderEntity order = row.order();
            OrderItemEntity item = row.item();
            ObjectNode node = mapper.createObjectNode();
            node.put("id", item.getId());
            node.put("productId", item.getProductId());
            node.put("productName", item.getProductName());
            node.put("submittedAt", order.getCreatedAt());
            node.put("result", order.getStatus() == OrderStatus.completed ? "成功" : "失败");
            putNullable(node, "closedAt", null);
            items.add(node);
        }
        ObjectNode result = pageNode(items, bounds[0], bounds[1], total);
        result.put("customerId", customer.getId());
        result.put("username", customer.getUsername());
        return result;
    }

    // ==================== 内部实现 ====================

    /** 分页口径与买家侧一致：页码从 1 起，每页 1~50 条。返回 {page,size,from,to}。 */
    private int[] bounds(int total, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 50);
        int from = Math.min((safePage - 1) * safeSize, total);
        int to = Math.min(from + safeSize, total);
        return new int[]{safePage, safeSize, from, to};
    }

    private ObjectNode pageNode(ArrayNode items, int page, int size, int total) {
        ObjectNode result = mapper.createObjectNode();
        result.set("items", items);
        result.put("page", page);
        result.put("size", size);
        result.put("total", total);
        result.put("totalPages", Math.max(1, (int) Math.ceil(total / (double) size)));
        return result;
    }

    private void putNullable(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field);
        else node.put(field, value);
    }
}
