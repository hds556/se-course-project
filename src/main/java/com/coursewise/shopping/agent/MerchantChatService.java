package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #14330 / FR-A-12 / API-40：商家智能体答疑 {@code POST /api/agent/chat}。
 *
 * <p><b>商品数据只从 {@link AgentProductFeed} 取</b>——与 {@code GET /api/agent/feed} 同源同口。
 * 答疑本身不直连数据库，因此平台通过 feed 看到的商品与答疑引用的商品必然一致；
 * 一旦 feed 的口径调整（例如新增可见性规则），答疑自动跟随，不会出现两套数据。
 *
 * <p>职责边界（BR-93 / BR-94）：
 * <ul>
 *   <li><b>仅答疑</b>：不建会话、不生成订单；被要求下单时明确拒绝并引导回平台智能体；</li>
 *   <li><b>不得编造</b>：参数、定制政策、售后政策一律以商品事实为准，系统没有的必须说"查不到"；</li>
 *   <li>响应建议 ≤ 10 秒（BR-95），超时按 500 / INTERNAL_ERROR 处理。</li>
 * </ul>
 */
@Service
public class MerchantChatService {

    /** 推荐商品数量上限（FR-X-03 规则 1）。 */
    private static final int MAX_RECOMMENDATIONS = 3;

    /** 同价位段判定：±30%（FR-X-03 规则 2）。 */
    private static final double PRICE_BAND = 0.30d;

    /** 提示词里最多注入几个商品的事实块，避免超出上下文。 */
    private static final int MAX_CONTEXT_PRODUCTS = 3;

    private static final Pattern ORDER_INTENT = Pattern.compile(
            "(帮我|给我|我要|替我|请)?(直接)?(下单|购买|买下|结算|提交订单|生成订单|付款|支付)");

    /**
     * 系统级售后口径（全部对应 SRS 与代码里真实存在的功能，可安全下发给模型）。
     *
     * <p>对应关系：取消分两段见 FR-C-10 / BR-17；发货后仅「开始发货」「交易完成」可发起售后见
     * FR-C-13 / BR-64；按明细行粒度见 BR-65；三种处理结果见 FR-S-14。
     * 系统<b>没有</b>的：运费（SRS 附录 C C-26 / BR-53 明确无运费）、退款到账时限、维修 /
     * 部分退款 / 售后协商留痕（EX-13 不在范围内）。
     */
    private static final String AFTER_SALE_POLICY =
            "取消订单：仅「开始发货」之前可取消，立即生效、不填原因；"
                    + "「客户下单 / 待支付」段未付款，无退款；"
                    + "「已支付 / 商家确认 / 备货完成」段已付款的，按原支付渠道原路退款（金额为订单总额）。"
                    + "售后申请：仅「开始发货」「交易完成」的订单可发起，按明细行粒度（只对其中某一件商品）；"
                    + "卖家处理结果有三种——同意退款（原路退款、不退货）、确认收到退货（库存回补 + 原路退款）、"
                    + "换货（线下寄换）。"
                    + "系统没有的：运费（无运费）、退款到账具体天数、维修 / 部分退款 / 售后协商留痕，"
                    + "这些要如实说系统没有固定口径。";

    private static final String SYSTEM_PROMPT = """
            你是一个中国电商店铺的客服智能体，只负责商品答疑，不承担下单。
            顾客已经提出了具体问题，你要直接给出答案，不要反问顾客、不要问"您想了解哪方面"。
            必须严格遵守以下规则：
            0) 回答前先逐项确认问题里问了哪几件事，每一件都要回答，不许只答其中一半。例如问"多少钱、容量多大"，
               价格和容量两个都要给出。
            1) 价格、可售库存、是否在售，一律以【商品事实】为准，必须直接说出具体数值，绝不能说查不到。
            2) 尺寸、重量、材质、容量、功能等参数，只能引用【商品事实】中"卖家填写的规格参数"字段的原文。
              该字段里写了哪一项就直接复述哪一项（例如写了"杯口直径 6.5cm"就算回答了尺寸）；
              只有该字段里确实完全没有某项信息时，才回答"卖家没有提供该信息，建议咨询卖家"，严禁自行编造数字。
            3) 售后与取消政策必须按【售后政策】回答：取消分段、退款是否原路、售后三种结果都用原文；
               但运费、退款到账的具体天数、维修与部分退款系统没有固定口径，
               要说明需与卖家协商，不得编造具体天数或金额。
               禁止改写状态与动作的对应关系。照下面逐条说，不要说「之间」「之前」：
               - 可发起售后：仅「开始发货」「交易完成」这两个状态；
               - 可取消订单：仅「开始发货」之前的状态（客户下单/待支付、已支付、商家确认、备货完成），
                 「开始发货」「交易完成」之后不能取消；
               - 取消订单的退款：「客户下单/待支付」未付款无退款；其余已付款状态按原渠道原路退款。
            4) 刻字、定制等加价与工期，系统完全没有记录，必须回答"系统里没有记录，建议咨询卖家"，不得猜数字。
            5) 如果顾客要求你直接下单、购买、付款、结算，必须明确说明你不承担下单，请回到平台智能体完成下单。
            6) 回答简洁、口语化，使用简体中文，不要输出商品 ID 列表，也不要提及不存在的商品。
            """;

    private final AgentProductFeed feed;
    private final DeepSeekChatClient llm;
    private final AgentProperties properties;
    private final ObjectMapper mapper;

    public MerchantChatService(AgentProductFeed feed, DeepSeekChatClient llm,
                               AgentProperties properties, ObjectMapper mapper) {
        this.feed = feed;
        this.llm = llm;
        this.properties = properties;
        this.mapper = mapper;
    }

    /**
     * 处理一次答疑。
     *
     * @param sessionId 会话 id（任意非空字符串，用于串联同一通咨询）
     * @param question  平台智能体转来的问题
     * @param context   {@code product_id}（可选，支持 id 或 SKU-<id>）与 {@code history}（可选）
     */
    public ObjectNode chat(String sessionId, String question, JsonNode context) {
        List<ProductEntity> history = historyProducts(context);
        ProductEntity anchor = anchorProduct(context, question, history);
        List<ProductEntity> relevant = relevantProducts(anchor, question);

        boolean wantsOrder = ORDER_INTENT.matcher(question).find() && !isProductSearchQuestion(question);
        String answer;
        if (wantsOrder) {
            answer = orderDecline(anchor);
        } else if (llm.configured()) {
            answer = askModel(question, anchor, relevant);
        } else {
            answer = retrieveAnswer(question, anchor, relevant);
        }

        ObjectNode result = mapper.createObjectNode();
        result.put("session_id", sessionId);
        result.put("answer", answer);
        ArrayNode array = result.putArray("products");
        recommend(anchor, relevant).forEach(array::add);
        result.put("answered_by", llm.configured() ? properties.getLlm().getModel() : "builtin-retrieval");
        return result;
    }

    // ==================== 上下文解析（全部经 AgentProductFeed） ====================

    /** 优先级：上下文商品 id → 历史对话最近关联商品 → 问题中出现的商品名。 */
    private ProductEntity anchorProduct(JsonNode context, String question, List<ProductEntity> history) {
        ProductEntity fromContext = productFromContext(context);
        if (fromContext != null) return fromContext;
        if (!history.isEmpty()) return history.get(history.size() - 1);
        return productByName(question);
    }

    private ProductEntity productFromContext(JsonNode context) {
        if (context == null || !context.isObject()) return null;
        JsonNode node = context.path("product_id");
        if (node.isMissingNode() || node.isNull()) return null;
        return feed.resolve(node.asText(""));
    }

    private List<ProductEntity> historyProducts(JsonNode context) {
        List<ProductEntity> result = new ArrayList<>();
        if (context == null || !context.isObject()) return result;
        JsonNode history = context.path("history");
        if (!history.isArray()) return result;
        int limit = Math.max(1, properties.getChatHistoryLimit());
        int start = Math.max(0, history.size() - limit);
        for (int i = start; i < history.size(); i++) {
            JsonNode turn = history.get(i);
            if (!turn.isObject()) continue;
            ProductEntity found = feed.resolve(turn.path("product_id").asText(""));
            if (found != null) result.add(found);
        }
        return result;
    }

    private ProductEntity productByName(String question) {
        if (question == null || question.isBlank()) return null;
        String lower = question.toLowerCase(Locale.ROOT);
        ProductEntity best = null;
        int bestLength = 0;
        for (ProductEntity candidate : feed.allDiscoverable()) {
            String name = candidate.getName();
            if (name == null || name.isBlank()) continue;
            if (lower.contains(name.toLowerCase(Locale.ROOT)) && name.length() > bestLength) {
                best = candidate;
                bestLength = name.length();
            }
        }
        return best;
    }

    /** 与本次咨询相关的商品（anchor 优先，其次关键词命中），供模型参考。 */
    private List<ProductEntity> relevantProducts(ProductEntity anchor, String question) {
        List<ProductEntity> result = new ArrayList<>();
        if (anchor != null) result.add(anchor);
        List<String> keywords = AgentProductFeed.keywords(question);
        if (!keywords.isEmpty()) {
            for (ProductEntity candidate : feed.allDiscoverable()) {
                if (anchor != null && anchor.getId().equals(candidate.getId())) continue;
                String haystack = (candidate.getName() + " "
                        + (candidate.getDescriptionText() == null ? "" : candidate.getDescriptionText()))
                        .toLowerCase(Locale.ROOT);
                for (String keyword : keywords) {
                    if (haystack.contains(keyword.toLowerCase(Locale.ROOT))) {
                        result.add(candidate);
                        break;
                    }
                }
            }
        }
        return result.size() <= MAX_CONTEXT_PRODUCTS ? result : result.subList(0, MAX_CONTEXT_PRODUCTS);
    }

    // ==================== 大模型通道 ====================

    private String askModel(String question, ProductEntity anchor, List<ProductEntity> relevant) {
        StringBuilder system = new StringBuilder(SYSTEM_PROMPT).append('\n');
        system.append("本次咨询涉及的商品事实如下（这是唯一可信信息来源）：\n");
        if (relevant.isEmpty()) {
            system.append("（无：本次问题未关联任何商品，或该商品在系统中不存在）\n");
        } else {
            for (ProductEntity product : relevant) {
                system.append("---\n").append(feed.promptBlock(product));
            }
        }
        system.append("【售后政策】").append(AFTER_SALE_POLICY).append('\n');
        system.append("【系统未记录的信息】刻字字数上限、刻字加价金额、定制工期、退货运费承担方、退款到账时限。");
        system.append("这些必须如实回答「系统里没有记录，建议咨询卖家」，不得给出具体数字。\n");

        List<DeepSeekChatClient.Message> messages = new ArrayList<>();
        messages.add(new DeepSeekChatClient.Message("system", system.toString()));
        if (anchor != null) {
            // 把商品 id 与问题合并成一条用户消息：多轮式"寒暄"会让模型反过来追问，偏离实际问答场景
            messages.add(new DeepSeekChatClient.Message("user",
                    "顾客就我店商品「" + anchor.getName() + "」（商品ID " + anchor.getId() + "）提问："
                            + question));
        } else {
            messages.add(new DeepSeekChatClient.Message("user", "顾客提问：" + question));
        }

        String answer = llm.complete(messages);
        return answer == null || answer.isBlank()
                ? "抱歉，我暂时查不到这个信息，建议联系卖家确认。"
                : answer;
    }

    // ==================== 内置检索式通道（未配置 key 时） ====================

    private String retrieveAnswer(String question, ProductEntity anchor, List<ProductEntity> relevant) {
        if (anchor == null) {
            if (relevant.isEmpty()) {
                return "抱歉，系统里没有找到与您问题相关的商品。可以告诉我具体商品名称或商品 ID 吗？"
                        + "（我这边只能基于本店已上架商品的真实信息作答）";
            }
            return "本店符合条件的商品有：" + relevant.stream()
                    .map(p -> p.getName() + "（" + yuan(p.getPriceCents()) + "）")
                    .collect(java.util.stream.Collectors.joining("；"))
                    + "。想了解其中哪一款？";
        }

        String lower = question.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        boolean offline = !anchor.isBuyable() || anchor.getStock() == null || anchor.getStock() <= 0;
        if (offline) {
            sb.append("这款商品「").append(anchor.getName()).append("」目前已停止销售或库存为 0，暂时无法购买。");
        }

        if (containsAny(lower, "价格", "多少钱", "几块", "售价", "便宜", "贵", "价位")) {
            sb.append("「").append(anchor.getName()).append("」当前售价 ").append(yuan(anchor.getPriceCents())).append("。");
        }
        if (containsAny(lower, "库存", "现货", "还有", "缺货", "有货")) {
            sb.append(offline ? "" : "当前可售库存 " + anchor.getStock() + " 件。");
        }
        if (containsAny(lower, "尺寸", "大小", "重量", "多大", "多长", "多高", "规格", "参数", "型号", "材质",
                "材料", "容量", "颜色", "用法", "怎么用", "洗碗机", "功能", "特点", "区别")) {
            String description = feed.plainDescription(anchor, 400);
            if (description.isBlank()) {
                sb.append("卖家没有在商品描述里填写具体参数，系统里查不到，建议直接咨询卖家。");
            } else {
                sb.append("商品描述原文：").append(description).append(' ');
                sb.append("描述里没写到的参数，系统里查不到，建议以卖家确认为准。");
            }
        }
        if (containsAny(lower, "刻字", "定制", "加价", "工期", "几天", "多久能到", "发货时间")) {
            sb.append("系统里没有记录刻字、定制加价与定制工期的具体政策，无法给出准确答案，"
                    + "建议联系卖家确认，避免给您错误信息。");
        }
        if (containsAny(lower, "退", "换", "售后", "退款", "运费", "到账", "不满意")) {
            sb.append(AFTER_SALE_POLICY);
        }

        if (sb.length() == 0) {
            sb.append("关于「").append(anchor.getName()).append("」，系统里的信息是：")
                    .append("售价 ").append(yuan(anchor.getPriceCents()));
            if (!offline) sb.append("，可售库存 ").append(anchor.getStock()).append(" 件");
            String description = feed.plainDescription(anchor, 200);
            if (!description.isBlank()) sb.append("，描述：").append(description);
            sb.append("。您想了解价格、库存、参数、定制还是售后？系统里没记录的内容我会如实说明查不到。");
        }
        return sb.toString();
    }

    private String orderDecline(ProductEntity anchor) {
        String subject = anchor == null ? "下单与付款" : "下单购买「" + anchor.getName() + "」";
        return "抱歉，" + subject + "我这边不承担。商家智能体只负责答疑，不能替您生成订单或收款。"
                + "请您回到平台购物智能体完成加入购物车与结算下单，订单生成后在商城网页里完成支付即可。"
                + (anchor == null ? "" : "如果您想确认规格或库存，我可以继续帮您核对。");
    }

    // ==================== 推荐（候选集来自 feed，必是在售有货真实商品） ====================

    /**
     * 推荐优先级（FR-X-03）：同类别 → 同价位段（±30%）→ 同类别其他 → 本次命中商品，最多 3 个。
     *
     * <p>候选池来自 {@link AgentProductFeed#allDiscoverable()}，即 feed 的可发现全集，
     * 因此推荐出的 id 一定能在 {@code GET /api/agent/feed} 中查到。
     * 商品无浏览量字段（属需求 14342，非本次范围），同层级用「库存充足度 + id」作稳定排序。
     */
    private List<String> recommend(ProductEntity anchor, List<ProductEntity> relevant) {
        List<ProductEntity> pool = anchor == null
                ? relevant
                : feed.allDiscoverable().stream()
                .filter(p -> !p.getId().equals(anchor.getId()))
                .toList();

        Comparator<ProductEntity> byStock = Comparator
                .comparingLong((ProductEntity p) -> p.getStock() == null ? 0L : p.getStock()).reversed()
                .thenComparing(ProductEntity::getId, Comparator.reverseOrder());

        Set<Long> picked = new LinkedHashSet<>();
        if (anchor == null) {
            pool.forEach(p -> picked.add(p.getId()));
        } else {
            Long categoryId = anchor.getCategoryId();
            // 1) 同类别
            pool.stream().filter(p -> categoryId != null && categoryId.equals(p.getCategoryId()))
                    .sorted(byStock).forEach(p -> picked.add(p.getId()));
            // 2) 同价位段 ±30%
            long base = anchor.getPriceCents();
            long low = (long) Math.floor(base * (1 - PRICE_BAND));
            long high = (long) Math.ceil(base * (1 + PRICE_BAND));
            pool.stream().filter(p -> p.getPriceCents() >= low && p.getPriceCents() <= high)
                    .sorted(byStock).forEach(p -> picked.add(p.getId()));
            // 3) 仍不足则用本次命中的相关商品补齐
            if (picked.size() < MAX_RECOMMENDATIONS) {
                relevant.stream().filter(p -> !p.getId().equals(anchor.getId()))
                        .forEach(p -> picked.add(p.getId()));
            }
        }

        List<String> result = new ArrayList<>();
        for (Long id : picked) {
            if (result.size() >= MAX_RECOMMENDATIONS) break;
            result.add(String.valueOf(id));
        }
        return result;
    }

    // ==================== 小工具 ====================

    private boolean isProductSearchQuestion(String question) {
        return containsAny(question, "什么", "哪些", "推荐", "有没有", "能不能买");
    }

    private boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) return true;
        }
        return false;
    }

    private String yuan(long cents) {
        return String.format(Locale.ROOT, "%.2f 元", cents / 100.0d);
    }
}
