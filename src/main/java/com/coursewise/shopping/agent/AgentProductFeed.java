package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.CategoryEntity;
import com.coursewise.shopping.domain.ProductEntity;
import com.coursewise.shopping.domain.ProductStatus;
import com.coursewise.shopping.repository.CategoryRepository;
import com.coursewise.shopping.repository.ProductRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 商品 feed 的唯一数据出口（SRS BR-78 / BR-90 / BR-92 / IC-17）。
 *
 * <p><b>重要架构约束：</b>商品对外只走这一条路。{@code GET /api/agent/feed} 与
 * 商家答疑 {@code POST /api/agent/chat} <b>都必须</b>经由本类取商品，
 * 答疑不得另开一条直连数据库的通道——否则平台通过 feed 看到的数据与答疑拿到的数据
 * 可能不一致，feed 也就失去了作为「商品唯一事实来源」的意义。
 *
 * <p>数据口径：
 * <ul>
 *   <li>{@code price} 直接取 {@code price_cents}——库里本来就以「分」存，天然等于 Web 端售价 × 100；</li>
 *   <li>{@code stock} 直接取 {@code product.stock}——该列即「可售库存」（下单时
 *       {@code ProductRepository.deductStock} 扣减、取消回补），不存在第二套口径；</li>
 *   <li>可见范围与 Web 端列表公式一致：{@code status='active' AND stock>0 AND category_id NOT NULL}。</li>
 * </ul>
 */
@Component
public class AgentProductFeed {

    /** 商品表只有发布时间一个时间戳，协议里的 updated_at 取同值而非凭空造时间。 */
    private static final int MAX_DESCRIPTION_CHARS = 600;

    private final ProductRepository products;
    private final CategoryRepository categories;
    private final ObjectMapper mapper;
    private final AgentProperties properties;

    public AgentProductFeed(ProductRepository products, CategoryRepository categories, ObjectMapper mapper,
                            AgentProperties properties) {
        this.products = products;
        this.categories = categories;
        this.mapper = mapper;
        this.properties = properties;
    }

    /** 分页结果。 */
    public record Page(List<ProductEntity> items, long total) {}

    /** 一页可发现商品：只含在售、可售库存 > 0、已归类，按发布时间倒序（与 Web 端列表同序）。 */
    public Page page(int page, int size) {
        Specification<ProductEntity> spec = (root, query, cb) -> cb.and(
                cb.isNotNull(root.get("categoryId")),
                cb.equal(root.get("status"), ProductStatus.active),
                cb.greaterThan(root.get("stock"), 0L));
        var found = products.findAll(spec, PageRequest.of(page - 1, size,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))));
        return new Page(found.getContent(), found.getTotalElements());
    }

    /** 全部可发现商品（即 feed 的全集，答疑检索与推荐都从这里取）。 */
    public List<ProductEntity> allDiscoverable() {
        return products.findByStatusIn(List.of(ProductStatus.active)).stream()
                .filter(p -> p.isBuyable() && p.getCategoryId() != null
                        && p.getStock() != null && p.getStock() > 0)
                .toList();
    }

    /**
     * 按 id / SKU 取单个商品。
     *
     * <p>刻意<b>不</b>限定「必须可购买」：答疑需要能回答「这件已下架的还能买吗」，
     * 因此这里只保证商品存在，是否可售由调用方用 {@link ProductEntity#isBuyable()} 判断。
     */
    public ProductEntity find(long id) {
        return products.findById(id).orElse(null);
    }

    /** 解析 {@code "3"} 或 {@code "SKU-3"} 形式的商品标识，非法返回 null。 */
    public ProductEntity resolve(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        if (value.regionMatches(true, 0, "SKU-", 0, 4)) value = value.substring(4);
        if (!value.matches("\\d{1,9}")) return null;
        return find(Long.parseLong(value));
    }

    /** 单商品的协议视图：feed 输出与答疑拼提示词都用它，保证两处字段完全一致。 */
    public ObjectNode view(ProductEntity product) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", String.valueOf(product.getId()));
        node.put("sku", skuOf(product.getId()));
        node.put("name", product.getName());
        node.put("price", product.getPriceCents());
        node.put("stock", product.getStock() == null ? 0L : product.getStock());
        node.put("category", categoryPath(product.getCategoryId()));
        node.put("description", describe(product, false));
        node.set("images", imageUrls(product));
        node.set("attributes", attributesOf(product));
        node.put("created_at", product.getCreatedAt());
        node.put("updated_at", product.getCreatedAt());
        return node;
    }

    /**
     * 供模型阅读的紧凑摘要，<b>内容全部取自 {@link #view} 的同一批字段</b>，
     * 只是换成纯文本并补上「是否在售」这一判断结论。
     */
    public String promptBlock(ProductEntity product) {
        ObjectNode v = view(product);
        String plain = plainDescription(product, MAX_DESCRIPTION_CHARS);
        return new StringBuilder()
                .append("商品ID: ").append(v.path("id").asText()).append('\n')
                .append("名称: ").append(v.path("name").asText()).append('\n')
                .append("类别: ").append(v.path("category").asText("未归类")).append('\n')
                .append("价格: ").append(v.path("price").asLong() / 100.0).append(" 元（")
                .append(v.path("price").asLong()).append(" 分）").append('\n')
                .append("可售库存: ").append(v.path("stock").asLong()).append('\n')
                .append("状态: ").append(product.isBuyable() && v.path("stock").asLong() > 0
                        ? "在售" : "已下架或售罄（不可购买）").append('\n')
                .append("卖家填写的规格参数（可能包含容量、重量、尺寸、材质，是唯一参数来源）: ")
                .append(plain.isBlank() ? "（卖家未填写）" : plain).append('\n')
                .toString();
    }

    /** 纯文本描述（剥掉富文本标签）。 */
    public String plainDescription(ProductEntity product, int limit) {
        String text = describe(product, true);
        if (limit > 0 && text.length() > limit) return text.substring(0, limit) + "…";
        return text;
    }

    private String describe(ProductEntity product, boolean plain) {
        if (plain) {
            String text = product.getDescriptionText();
            if (text != null && !text.isBlank()) return text.strip();
            return Jsoup.parse(product.getDescription() == null ? "" : product.getDescription()).text();
        }
        String html = product.getDescription();
        if (html == null || html.isBlank()) {
            String text = product.getDescriptionText();
            return text == null ? "" : text;
        }
        return html;
    }

    private com.fasterxml.jackson.databind.node.ArrayNode imageUrls(ProductEntity product) {
        var images = mapper.createArrayNode();
        String json = product.getImagesJson();
        if (json == null || json.isBlank()) {
            if (product.getImage() != null && !product.getImage().isBlank())
                images.add(absoluteImageUrl(product.getImage()));
            return images;
        }
        try {
            var parsed = mapper.readTree(json);
            if (parsed.isArray()) {
                for (var item : parsed) {
                    if (item.isTextual() && !item.asText().isBlank()) images.add(absoluteImageUrl(item.asText()));
                }
            }
        } catch (Exception ignored) {
            if (product.getImage() != null && !product.getImage().isBlank())
                images.add(absoluteImageUrl(product.getImage()));
        }
        if (images.isEmpty() && product.getImage() != null && !product.getImage().isBlank()) {
            images.add(absoluteImageUrl(product.getImage()));
        }
        return images;
    }

    /**
     * S5：feed 的 {@code images} 必须是公网可访问的 https 绝对地址（平台会点开链接验证）。
     * 商品表里存的是 {@code /uploads/xxx.jpg} 这样的站内相对路径，这里用
     * {@code shopping.agent.base-url}（发现文档的对外基地址）拼成绝对地址；
     * 若未配置对外基地址（本地测试/开发），保持原样不做拼接。
     */
    public String absoluteImageUrl(String raw) {
        if (raw == null || raw.isBlank()) return raw;
        String value = raw.trim();
        if (value.startsWith("https://") || value.startsWith("http://")) return value;
        String base = agentBaseUrl();
        if (base == null || base.isBlank()) return value;
        String trimmedBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return trimmedBase + (value.startsWith("/") ? value : "/" + value);
    }

    /** 对外基地址来自 {@code AgentProperties.baseUrl}（与发现文档的 baseUrl 同源）。 */
    private String agentBaseUrl() {
        return properties == null ? null : properties.getBaseUrl();
    }

    /**
     * 商品表没有键值属性模型，只给出可追溯的客观字段，不虚构参数（S10：仅补充真实结构化字段，
     * 如价格的「元」展示值与类别路径，仍不改商品表、不做无依据的参数抽取）。
     */
    private ObjectNode attributesOf(ProductEntity product) {
        ObjectNode attributes = mapper.createObjectNode();
        attributes.put("status", product.getStatus() == null ? null : product.getStatus().code());
        attributes.put("category_id", product.getCategoryId());
        attributes.put("category_path", categoryPath(product.getCategoryId()));
        attributes.put("price_yuan", String.format(java.util.Locale.ROOT, "%.2f", product.getPriceCents() / 100.0d));
        attributes.put("description_text", product.getDescriptionText());
        return attributes;
    }

    /** 二级类别路径，如「手机数码 / 手机」。 */
    public String categoryPath(Long candidateId) {
        if (candidateId == null) return null;
        CategoryEntity leaf = categories.findById(candidateId).orElse(null);
        if (leaf == null) return null;
        if (leaf.getParentId() == null) return leaf.getName();
        String parent = categories.findById(leaf.getParentId()).map(CategoryEntity::getName).orElse(null);
        return parent == null ? leaf.getName() : parent + " / " + leaf.getName();
    }

    /** SKU 约定：每个商品 id 即一个可下单 SKU（BR-79）。 */
    public String skuOf(Long id) {
        return "SKU-" + id;
    }

    /** 关键词分词（中文二元切分 + 英文按词），供答疑检索。 */
    public static List<String> keywords(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isBlank()) return result;
        String normalized = text.toLowerCase(java.util.Locale.ROOT);
        for (String token : normalized.split("[^\\p{IsHan}a-z0-9]+")) {
            if (token.isBlank()) continue;
            if (token.matches("[\\p{IsHan}]+")) {
                if (token.length() <= 2) {
                    result.add(token);
                } else {
                    for (int i = 0; i < token.length() - 1; i++) result.add(token.substring(i, i + 2));
                    result.add(token);
                }
            } else {
                result.add(token);
            }
        }
        return result;
    }
}
