package com.coursewise.shopping.aftersale;

import com.coursewise.shopping.ShopWriteTransaction;
import com.coursewise.shopping.ShoppingService;
import com.coursewise.shopping.customer.CustomerService;
import com.coursewise.shopping.domain.OrderEntity;
import com.coursewise.shopping.domain.OrderItemEntity;
import com.coursewise.shopping.domain.OrderStatus;
import com.coursewise.shopping.repository.CustomerRepository;
import com.coursewise.shopping.repository.OrderItemRepository;
import com.coursewise.shopping.repository.OrderRepository;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static com.coursewise.shopping.aftersale.AfterSaleRequest.Resolution;
import static com.coursewise.shopping.aftersale.AfterSaleRequest.Status;

@Service
class AfterSaleService {
    private final AfterSaleRepository requests;
    private final AfterSaleSettlementRepository settlements;
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final ProductRepository products;
    private final CustomerRepository customers;
    private final CustomerService customerAuth;
    private final ShoppingService sellerAuth;
    private final ShopWriteTransaction writes;
    private final AfterSaleImages images;
    private final ObjectMapper mapper;

    AfterSaleService(AfterSaleRepository requests, AfterSaleSettlementRepository settlements,
                     OrderRepository orders, OrderItemRepository items, ProductRepository products,
                     CustomerRepository customers, CustomerService customerAuth, ShoppingService sellerAuth,
                     ShopWriteTransaction writes, AfterSaleImages images, ObjectMapper mapper) {
        this.requests = requests;
        this.settlements = settlements;
        this.orders = orders;
        this.items = items;
        this.products = products;
        this.customers = customers;
        this.customerAuth = customerAuth;
        this.sellerAuth = sellerAuth;
        this.writes = writes;
        this.images = images;
        this.mapper = mapper;
    }

    ObjectNode apply(String session, long orderId, long itemId, String title, String description,
                     List<MultipartFile> uploads) {
        long buyerId = customerAuth.requireCustomer(session).getId();
        String cleanTitle = title == null ? "" : title.strip();
        String cleanDescription = description == null ? "" : description.strip();
        if (cleanTitle.isBlank() || cleanTitle.codePointCount(0, cleanTitle.length()) > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1 至 128 字的售后标题");
        }
        if (cleanDescription.codePointCount(0, cleanDescription.length()) > 4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "售后描述不能超过 4000 字");
        }
        var attachments = images.validate(uploads);
        return writes.execute(() -> {
            var order = orders.findByIdAndCustomerId(orderId, buyerId)
                    .orElseThrow(() -> missing("订单不存在"));
            var line = requireLine(order.getId(), itemId);
            if (order.getStatus() != OrderStatus.shipped && order.getStatus() != OrderStatus.completed) {
                throw conflict("订单开始发货后才可以申请售后");
            }
            if (requests.existsByOrderItemIdAndPendingSlot(itemId, 1)) {
                throw conflict("这条订单明细已有待处理的售后申请");
            }
            var request = new AfterSaleRequest();
            request.orderId = orderId;
            request.orderItemId = itemId;
            request.customerId = buyerId;
            request.title = cleanTitle;
            request.description = cleanDescription;
            request.createdAt = Instant.now();
            request.imageKeys = images.store(attachments);
            requests.saveAndFlush(request);
            return view(request, order, line, false);
        });
    }

    @Transactional(readOnly = true)
    public ObjectNode customerList(String session) {
        long buyerId = customerAuth.requireCustomer(session).getId();
        return list(requests.findAllByCustomerIdOrderByCreatedAtDescIdDesc(buyerId), false);
    }

    @Transactional(readOnly = true)
    public ObjectNode sellerList(String session) {
        sellerAuth.requireSession(session);
        return list(requests.findAllByOrderByCreatedAtDescIdDesc(), true);
    }

    ObjectNode cancel(String session, long id) {
        long buyerId = customerAuth.requireCustomer(session).getId();
        return writes.execute(() -> {
            var request = requests.findByIdAndCustomerId(id, buyerId)
                    .orElseThrow(() -> missing("售后申请不存在"));
            requirePending(request);
            request.finish(Status.closed, Instant.now());
            return view(requests.saveAndFlush(request), false);
        });
    }

    ObjectNode resolve(String session, long id, Resolution action) {
        sellerAuth.requireSession(session);
        return writes.execute(() -> {
            var request = requireRequest(id);
            requirePending(request);
            var order = requireOrder(request.orderId);
            var line = requireLine(order.getId(), request.orderItemId);
            var prior = settlements.findById(line.getId()).orElse(null);
            Resolution result = action;
            if (action == Resolution.exchange && !canExchange(line, prior)) {
                result = Resolution.refund;
            }
            Instant now = Instant.now();
            if (result != Resolution.exchange) {
                settle(request, order, line, prior, result == Resolution.return_refund, now);
            }
            request.resolution = result;
            request.finish(Status.completed, now);
            return view(requests.saveAndFlush(request), true);
        });
    }

    private void settle(AfterSaleRequest request, OrderEntity order, OrderItemEntity line,
                        AfterSaleSettlement prior, boolean returnReceived, Instant now) {
        if (order.getPayChannel() == null) {
            throw conflict("此订单没有支付渠道记录，无法原路退款");
        }
        var settlement = prior == null
                ? new AfterSaleSettlement(line.getId(), order.getPayChannel(), line.subtotalCents(), now)
                : prior;
        request.refundReused = prior != null;

        if (returnReceived && !settlement.stockRestored) {
            // The order cancellation endpoint would also refund and restock other lines.
            if (order.getStatus() == OrderStatus.shipped
                    && orders.cancelIfStatus(order.getId(), OrderStatus.shipped) != 1) {
                throw conflict("订单状态已经变化，请刷新后重试");
            }
            if (products.restoreStock(line.getProductId(), line.getQuantity()) != 1) {
                throw conflict("商品记录不存在，无法回补库存");
            }
            settlement.stockRestored = true;
            request.restoredQuantity = line.getQuantity();
        }
        // The order/stock updates clear the persistence context. Save the receipt and request after both.
        settlements.saveAndFlush(settlement);
    }

    @Transactional(readOnly = true)
    public AfterSaleImages.Attachment customerImage(String session, long id, int index) {
        long buyerId = customerAuth.requireCustomer(session).getId();
        var request = requests.findByIdAndCustomerId(id, buyerId)
                .orElseThrow(() -> missing("售后申请不存在"));
        return images.load(request.imageKeys, index);
    }

    @Transactional(readOnly = true)
    public AfterSaleImages.Attachment sellerImage(String session, long id, int index) {
        sellerAuth.requireSession(session);
        return images.load(requireRequest(id).imageKeys, index);
    }

    private ObjectNode list(List<AfterSaleRequest> entries, boolean seller) {
        var result = mapper.createArrayNode();
        entries.forEach(entry -> result.add(view(entry, seller)));
        return mapper.createObjectNode().set("items", result);
    }

    private ObjectNode view(AfterSaleRequest request, boolean seller) {
        return view(request, requireOrder(request.orderId), requireLine(request.orderId, request.orderItemId), seller);
    }

    private ObjectNode view(AfterSaleRequest request, OrderEntity order, OrderItemEntity line, boolean seller) {
        var settlement = settlements.findById(line.getId()).orElse(null);
        var receipt = request.resolution == Resolution.refund || request.resolution == Resolution.return_refund
                ? settlement : null;
        var result = mapper.createObjectNode()
                .put("id", request.id)
                .put("orderId", request.orderId)
                .put("orderItemId", request.orderItemId)
                .put("orderNumber", String.format(Locale.ROOT, "%08d", order.getId()))
                .put("orderStatus", order.getStatus().code())
                .put("productName", line.getProductName())
                .put("quantity", line.getQuantity())
                .put("lineAmountCents", line.subtotalCents())
                .put("title", request.title)
                .put("description", request.description)
                .put("status", request.status.name())
                .put("statusLabel", request.status.label)
                .put("createdAt", request.createdAt.toString())
                .put("completedAt", request.completedAt == null ? null : request.completedAt.toString())
                .put("resolution", request.resolution == null ? null : request.resolution.name())
                .put("resolutionLabel", request.resolution == null ? null : request.resolution.label)
                .put("refundAmountCents", receipt == null ? 0 : receipt.amountCents)
                .put("refundedAt", receipt == null ? null : receipt.refundedAt.toString())
                .put("payChannel", receipt == null ? null : receipt.payChannel.code())
                .put("payChannelLabel", receipt == null ? null : receipt.payChannel.label())
                .put("refundReused", request.refundReused)
                .put("restoredQuantity", request.restoredQuantity);
        if (seller) {
            result.put("customerName", customers.findById(request.customerId)
                    .map(customer -> customer.getUsername()).orElse(""));
            result.put("canExchange", request.status == Status.pending && canExchange(line, settlement));
        }
        String prefix = seller ? "/api/admin/after-sales/" : "/api/after-sales/";
        var urls = result.putArray("images");
        int count = AfterSaleImages.keys(request.imageKeys).size();
        for (int index = 0; index < count; index++) urls.add(prefix + request.id + "/images/" + index);
        return result;
    }

    private boolean canExchange(OrderItemEntity line, AfterSaleSettlement prior) {
        if (prior != null) return false;
        return products.findById(line.getProductId())
                .filter(product -> product.isBuyable() && product.getStock() != null && product.getStock() > 0)
                .isPresent();
    }

    private OrderEntity requireOrder(long id) {
        return orders.findById(id).orElseThrow(() -> missing("订单不存在"));
    }

    private OrderItemEntity requireLine(long orderId, long itemId) {
        return items.findById(itemId)
                .filter(item -> Objects.equals(item.getOrderId(), orderId))
                .orElseThrow(() -> missing("订单明细不存在"));
    }

    private AfterSaleRequest requireRequest(long id) {
        return requests.findById(id).orElseThrow(() -> missing("售后申请不存在"));
    }

    private void requirePending(AfterSaleRequest request) {
        if (request.status != Status.pending) throw conflict("只有待处理的售后申请可以操作");
    }

    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
