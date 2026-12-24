package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * #14330 / FR-A-12 / API-40：商家智能体答疑 {@code POST /api/agent/chat}。
 *
 * <p>采用<b>两阶段流水线</b>：
 * <ol>
 *   <li><b>第一步 · 问题分析</b>（{@link QuestionAnalyzer}）：结构化拆解顾客问题——问了几件事、
 *       属于哪类意图（价格/库存/规格/定制/售后/推荐/下单）、是否需要商品事实与售后政策、
 *       命中哪些系统未记录字段。</li>
 *   <li><b>第二步 · 作答</b>（{@link AnswerComposer}）：只依据第一步的分析结果与定向证据逐条作答，
 *       并由后置校验拦截编造数字（BR-93）。</li>
 * </ol>
 *
 * <p>两条通道共用同一份「商品事实块」（来自 {@link AgentProductFeed}，与 feed 同源）：
 * 大模型不可用 / 未配置 key 时，分析回退规则分析、作答回退规则作答，仍能如实回答价格、库存、
 * 规格、售后与定制口径，不编造、不下单。
 *
 * <p>职责边界（BR-93 / BR-94）：
 * <ul>
 *   <li><b>仅答疑</b>：不建会话、不生成订单；被要求下单时明确拒绝并引导回平台智能体；</li>
 *   <li><b>不得编造</b>：参数、定制政策、售后政策一律以商品事实为准，系统没有的必须说「查不到」；</li>
 *   <li>响应建议 ≤ 10 秒（BR-95），超时按 500 / INTERNAL_ERROR 处理。</li>
 * </ul>
 */
@Service
public class MerchantChatService {

    /** 提示词里最多注入几个商品的事实块，避免超出上下文。 */
    private static final int MAX_CONTEXT_PRODUCTS = 3;

    private final AgentProductFeed feed;
    private final AgentRecommendationService recommendations;
    private final DeepSeekChatClient llm;
    private final AgentProperties properties;
    private final ObjectMapper mapper;
    private final QuestionAnalyzer analyzer;
    private final AnswerComposer composer;

    public MerchantChatService(AgentProductFeed feed, AgentRecommendationService recommendations,
                               DeepSeekChatClient llm, AgentProperties properties, ObjectMapper mapper,
                               QuestionAnalyzer analyzer, AnswerComposer composer) {
        this.feed = feed;
        this.recommendations = recommendations;
        this.llm = llm;
        this.properties = properties;
        this.mapper = mapper;
        this.analyzer = analyzer;
        this.composer = composer;
    }

    /**
     * 处理一次答疑。
     *
     * @param sessionId 会话 id（任意非空字符串，用于串联同一通咨询）
     * @param question  平台智能体转来的问题
     * @param context   {@code product_id}（可选，支持 id 或 SKU-<id>）与 {@code history}（可选）
     */
    public ObjectNode chat(String sessionId, String question, JsonNode context) {
        String requestedProductId = requestedProductId(context);
        List<ProductEntity> history = historyProducts(context);
        ProductEntity anchor = anchorProduct(context, question, history, requestedProductId != null);
        boolean explicitProductMissing = requestedProductId != null && anchor == null;
        // 整店咨询（平台没带 product_id、问题也没点名商品）：相关商品取整店可发现商品的前几件，
        // 让「你们卖什么 / 哪款配送到新疆」这类问题有真实依据可答，同时推荐仍来自 feed。
        List<ProductEntity> relevant = explicitProductMissing ? List.of()
                : (anchor == null && history.isEmpty() ? storefrontRelevant()
                        : relevantProducts(anchor, question));

        // 第一步：问题分析（LLM 优先，规则硬兜底）
        QuestionAnalyzer.Analysis analysis = analyzer.analyze(question, anchor);

        // 第二步：作答
        String answer;
        if (analysis.orderIntent()) {
            answer = orderDecline(anchor);
        } else if (explicitProductMissing) {
            // 平台带了 product_id 但商品不存在：必须如实说找不到，不能悄悄降级为整店清单
            answer = "抱歉，系统里没有找到该商品（商品ID " + requestedProductId
                    + "），可能已下架或不存在。可以确认一下商品 ID 吗？"
                    + "（我只能基于本店已上架商品的真实信息作答）";
        } else {
            answer = composer.compose(question, analysis, anchor, relevant);
        }

        ObjectNode result = mapper.createObjectNode();
        result.put("session_id", sessionId);
        result.put("answer", answer);
        ArrayNode array = result.putArray("products");
        recommendations.recommend(anchor, relevant, explicitProductMissing).forEach(array::add);
        result.put("answered_by", llm.configured() ? properties.getLlm().getModel() : "builtin-retrieval");
        result.set("analysis", analysisNode(analysis));
        return result;
    }

    /** 响应里的可选分析字段（只增不改，平台可忽略）。 */
    private ObjectNode analysisNode(QuestionAnalyzer.Analysis analysis) {
        ObjectNode node = mapper.createObjectNode();
        ArrayNode intents = node.putArray("intents");
        analysis.intents().forEach(intent -> intents.add(intent.name().toLowerCase(Locale.ROOT)));
        ArrayNode subs = node.putArray("sub_questions");
        analysis.subQuestions().forEach(subs::add);
        ArrayNode unknown = node.putArray("unknown_fields");
        analysis.unknownFields().forEach(unknown::add);
        node.put("order_intent", analysis.orderIntent());
        node.put("analyzed_by", analysis.analyzedBy());
        return node;
    }

    // ==================== 上下文解析（全部经 AgentProductFeed） ====================

    private String requestedProductId(JsonNode context) {
        if (context == null || !context.isObject()) return null;
        JsonNode node = context.path("product_id");
        if (node.isMissingNode() || node.isNull()) return null;
        String value = node.asText("").trim();
        return value.isEmpty() ? null : value;
    }

    /** 优先级：显式上下文商品 id → 历史对话最近关联商品 → 问题中出现的商品名。 */
    private ProductEntity anchorProduct(JsonNode context, String question, List<ProductEntity> history,
                                        boolean hasExplicitProductId) {
        if (hasExplicitProductId) return productFromContext(context);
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

    /** 整店咨询（平台未带 product_id）：全部可发现商品作为证据范围与推荐候选。 */
    private List<ProductEntity> storefrontRelevant() {
        List<ProductEntity> all = new ArrayList<>(feed.allDiscoverable());
        all.sort(java.util.Comparator.comparing(ProductEntity::getId));
        return all;
    }

    // ==================== 下单拒绝（BR-94） ====================

    private String orderDecline(ProductEntity anchor) {
        String subject = anchor == null ? "下单与付款" : "下单购买「" + anchor.getName() + "」";
        return "抱歉，" + subject + "我这边不承担。商家智能体只负责答疑，不能替您生成订单或收款。"
                + "请您回到平台购物智能体完成加入购物车与结算下单，订单生成后在商城网页里完成支付即可。"
                + (anchor == null ? "" : "如果您想确认规格或库存，我可以继续帮您核对。");
    }
}
