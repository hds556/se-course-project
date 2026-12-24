package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 商家智能体流水线第一步：<b>问题分析</b>（Analyzer）。
 *
 * <p>职责：把一句自然语言问题拆成结构化的「分析结果」——问了几件事、每件事属于哪类意图、
 * 是否需要商品事实 / 售后政策、命中哪些系统未记录的字段、是否存在下单意图。
 * 后续的证据装配与作答都只消费这份结构化结果，不再让模型直接面对原始问题瞎答。
 *
 * <p><b>两条通道</b>：
 * <ul>
 *   <li>大模型通道：要求模型输出严格 JSON；解析失败、超时、未配置 key 时静默回退规则分析；</li>
 *   <li>规则通道：关键词 + 正则分析，<b>永远可运行</b>，既是大模型的兜底，也是无 key 部署时的正式实现。</li>
 * </ul>
 *
 * <p>规则通道是硬兜底：即使模型分析了「没有下单意图」，只要问题文本命中下单正则，
 * 仍以规则结果为准拒绝（BR-94 不依赖模型自觉）。
 */
@Component
public class QuestionAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(QuestionAnalyzer.class);

    /** 意图枚举（与下游证据装配、SRS S-31 三类深度咨询对齐）。 */
    public enum Intent {
        PRICE, STOCK, SPEC, CUSTOMIZATION, AFTER_SALE, RECOMMEND, ORDER, OTHER
    }

    /**
     * 结构化分析结果。
     *
     * @param intents             命中的意图（有序去重）
     * @param subQuestions        问题拆解出的子问题（逐项作答的依据）
     * @param needProductFacts    是否需要注入商品事实块
     * @param needAfterSalePolicy 是否需要注入售后政策
     * @param unknownFields       命中的系统未记录字段（刻字加价、定制工期、退货运费、退款到账时限等）
     * @param orderIntent         是否存在下单/付款/结算意图（BR-94 必须拒绝）
     * @param productMention      问题里显式提到的商品名（无则空串）
     * @param analyzedBy          {@code llm} 或 {@code rule}
     */
    public record Analysis(List<Intent> intents,
                           List<String> subQuestions,
                           boolean needProductFacts,
                           boolean needAfterSalePolicy,
                           List<String> unknownFields,
                           boolean orderIntent,
                           String productMention,
                           String analyzedBy) {

        public boolean has(Intent intent) {
            return intents.contains(intent);
        }
    }

    /** 下单意图正则（与旧实现保持同一口径，避免行为漂移）。 */
    private static final java.util.regex.Pattern ORDER_INTENT = java.util.regex.Pattern.compile(
            "(帮我|给我|我要|替我|请)?(直接)?(下单|购买|买下|结算|提交订单|生成订单|付款|支付)");

    /** 商品搜索类问题，命中这些词时下单正则不算「下单意图」（避免误伤「能不能买」）。 */
    private static final List<String> SEARCH_MARKERS = List.of("什么", "哪些", "推荐", "有没有", "能不能买");

    private static final List<String> PRICE_WORDS = List.of(
            "价格", "多少钱", "几块", "售价", "便宜", "贵", "价位", "价钱", "费用");

    private static final List<String> STOCK_WORDS = List.of(
            "库存", "现货", "还有", "缺货", "有货", "有没有货", "几件", "售罄", "卖完", "能买吗", "还能买");

    private static final List<String> SPEC_WORDS = List.of(
            "尺寸", "大小", "重量", "多重", "多大", "多长", "多高", "规格", "参数", "型号", "材质", "材料",
            "容量", "颜色", "用法", "怎么用", "洗碗机", "功能", "特点", "区别", "适用", "场景", "用途",
            "保温", "保冷", "耐高温", "能装", "口径", "直径");

    private static final List<String> CUSTOM_WORDS = List.of(
            "刻字", "定制", "加价", "工期", "印字", "刻名", "专属", "订制", "雕花");

    private static final List<String> AFTER_SALE_WORDS = List.of(
            "退", "换", "售后", "退款", "运费", "到账", "不满意", "保修", "维修", "退货", "换货");

    private static final List<String> RECOMMEND_WORDS = List.of(
            "推荐", "类似", "别的", "还有没有", "其他商品", "替代", "同款", "差不多");

    /** 系统明确没有记录的字段：问题命中即需要让作答如实说「查不到」。 */
    private static final List<String> UNKNOWN_FIELD_WORDS_SUB = List.of(
            "加价", "加多少钱", "工期", "几天", "多久能到", "发货时间", "刻字", "定制");

    private final DeepSeekChatClient llm;
    private final AgentProperties properties;
    private final ObjectMapper mapper;

    public QuestionAnalyzer(DeepSeekChatClient llm, AgentProperties properties, ObjectMapper mapper) {
        this.llm = llm;
        this.properties = properties;
        this.mapper = mapper;
    }

    /**
     * 分析顾客问题。
     *
     * @param question 原始问题
     * @param anchor   已锚定的商品（可为 null，表示问题不针对具体在售商品）
     */
    public Analysis analyze(String question, ProductEntity anchor) {
        Analysis rule = ruleAnalyze(question, anchor);
        // 下单意图是 BR-94 的硬约束：规则层判定为真时直接返回，不调模型，
        // 也不给模型任何「顺水推舟答应下单」的机会。
        if (rule.orderIntent()) {
            return rule;
        }
        if (!properties.isPipelineEnabled() || !llm.configured()) {
            return rule;
        }
        try {
            Analysis llmResult = llmAnalyze(question, anchor, rule);
            return mergeWithRule(llmResult, rule);
        } catch (RuntimeException e) {
            log.debug("问题分析大模型通道失败，回退规则分析: {}", e.getMessage());
            return rule;
        }
    }

    // ==================== 大模型通道 ====================

    private static final String ANALYZER_PROMPT = """
            你是电商客服系统的「问题分析器」。你的唯一任务是把顾客的一句话拆成结构化 JSON，
            不做回答，不做推测，不脑补问题里没问过的东西。

            输出必须是一个 JSON 对象，字段如下（全部必填，不要输出 Markdown 代码块以外的任何解释）：
            {
              "intents": ["price"|"stock"|"spec"|"customization"|"after_sale"|"recommend"|"order"|"other"],
              "sub_questions": ["顾客一口气问了哪些事，每件事拆成一条独立的短问句"],
              "need_product_facts": true 或 false（是否必须依据商品参数/价格/库存才能答）,
              "need_after_sale_policy": true 或 false（是否涉及退货/退款/换货/售后流程）,
              "unknown_fields": ["问题涉及但系统不确定是否记录的字段，例如：刻字加价、定制工期、退货运费、退款到账时限"],
              "order_intent": true 或 false（顾客是否要求直接下单/付款/结算）,
              "product_mention": "问题中提到的商品名，没有就填空字符串"
            }

            注意：
            1) intents 只能使用上述 8 个枚举值，可多选，去重，顺序按问题里出现的先后。
            2) sub_questions 必须把顾客的话按「问了哪几件事」拆开，不能只给一条笼统的复述；
               例如「多少钱、容量多大」要拆成「价格是多少」「容量多大」两条。
            3) 顾客只是问商品是否可买（如「能不能买」「能不能下单买」）时，order_intent 必须为 false；
               顾客明确要求「帮我下单/代我付款」时，order_intent 必须为 true。
            4) 不要回答，不要输出 JSON 以外的内容。
            """;

    private Analysis llmAnalyze(String question, ProductEntity anchor, Analysis rule) {
        StringBuilder user = new StringBuilder();
        user.append("顾客提问：").append(question).append('\n');
        if (anchor != null) {
            user.append("咨询商品：").append(anchor.getName());
            String category = anchor.getCategoryId() == null ? "" : String.valueOf(anchor.getCategoryId());
            if (!category.isEmpty()) user.append("（商品ID ").append(anchor.getId()).append("）");
            user.append('\n');
        } else {
            user.append("本次问题没有明确商品。\n");
        }
        user.append("规则预分析（仅供参考，可修正）：intents=").append(rule.intents())
                .append(", order_intent=").append(rule.orderIntent()).append('\n');
        user.append("请只输出 JSON。");

        String reply = llm.complete(
                List.of(new DeepSeekChatClient.Message("system", ANALYZER_PROMPT),
                        new DeepSeekChatClient.Message("user", user.toString())),
                properties.getLlm().getAnalyzeTimeout(), 0.0d);
        return parseLlmAnalysis(reply, rule);
    }

    /** 解析模型输出的 JSON；容错 Markdown 代码块围栏与前后多余说明。 */
    Analysis parseLlmAnalysis(String reply, Analysis rule) {
        String json = extractJson(reply);
        if (json == null) throw new IllegalStateException("分析结果不是合法 JSON");
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("分析结果 JSON 解析失败", e);
        }
        if (root == null || !root.isObject()) throw new IllegalStateException("分析结果不是 JSON 对象");

        Set<Intent> intents = new LinkedHashSet<>();
        JsonNode intentNode = root.path("intents");
        if (intentNode.isArray()) {
            for (JsonNode value : intentNode) {
                Intent intent = parseIntent(value.asText(""));
                if (intent != null) intents.add(intent);
            }
        }
        List<String> subQuestions = strings(root.path("sub_questions"));
        List<String> unknownFields = strings(root.path("unknown_fields"));
        boolean needFacts = root.path("need_product_facts").asBoolean(true);
        boolean needAfterSale = root.path("need_after_sale_policy").asBoolean(intents.contains(Intent.AFTER_SALE));
        boolean orderIntent = root.path("order_intent").asBoolean(intents.contains(Intent.ORDER));
        String mention = root.path("product_mention").asText("").trim();

        // 模型没给任何有效意图时视为分析无效，走规则兜底（避免空分析拼出空答案）
        if (intents.isEmpty() && rule.intents().isEmpty()) {
            throw new IllegalStateException("分析结果未给出有效意图");
        }
        if (intents.isEmpty()) intents.addAll(rule.intents());
        return new Analysis(List.copyOf(intents),
                subQuestions.isEmpty() ? rule.subQuestions() : subQuestions,
                needFacts, needAfterSale, unknownFields, orderIntent, mention, "llm");
    }

    /**
     * 规则分析结果与大模型结果合并：<b>规则是硬兜底</b>。
     * <ul>
     *   <li>下单意图：任一方判定为真即为真（BR-94 不能靠模型自觉）；</li>
     *   <li>未知字段：取并集，多拦不放过（BR-93）；</li>
     *   <li>意图：模型结果为主，但规则命中的意图必须保留（防止模型漏答某一半）。</li>
     * </ul>
     */
    private Analysis mergeWithRule(Analysis llm, Analysis rule) {
        Set<Intent> intents = new LinkedHashSet<>(llm.intents());
        intents.addAll(rule.intents());
        List<String> subQuestions = dedupeSubQuestions(llm.subQuestions(), rule.subQuestions());
        Set<String> unknown = new LinkedHashSet<>(llm.unknownFields());
        unknown.addAll(rule.unknownFields());

        return new Analysis(List.copyOf(intents), List.copyOf(subQuestions),
                llm.needProductFacts() || rule.needProductFacts(),
                llm.needAfterSalePolicy() || rule.needAfterSalePolicy(),
                List.copyOf(unknown),
                llm.orderIntent() || rule.orderIntent(),
                llm.productMention().isBlank() ? rule.productMention() : llm.productMention(),
                "llm");
    }

    /**
     * 合并问题拆解结果并去重：模型常把整句原样作为子问题，再与规则切分的长片段重复；
     * 去掉标点后互为包含的条目只保留更短的一条，保证「问了什么」一栏干净。
     */
    private List<String> dedupeSubQuestions(List<String> llm, List<String> rule) {
        List<String> candidates = new ArrayList<>(llm);
        candidates.addAll(rule);
        List<String> result = new ArrayList<>();
        for (String candidate : candidates) {
            String stripped = candidate.replaceAll("[，,；;、\\s]", "");
            if (stripped.isEmpty()) continue;
            boolean covered = false;
            for (int i = 0; i < result.size(); i++) {
                String existing = strip(result.get(i));
                if (existing.equals(stripped)) { covered = true; break; }
                if (stripped.contains(existing)) {
                    // 已有更短的等价条目，直接丢弃当前更长的
                    covered = true;
                    break;
                }
                if (existing.contains(stripped)) {
                    // 当前更短，覆盖掉更长的旧条目
                    result.set(i, candidate);
                    covered = true;
                    break;
                }
            }
            if (!covered) result.add(candidate);
        }
        return result;
    }

    private static String strip(String text) {
        return text.replaceAll("[，,；;、\\s]", "");
    }

    // ==================== 规则通道 ====================

    /** 关键词 + 正则分析；不依赖任何外部资源，永远可运行。 */
    Analysis ruleAnalyze(String question, ProductEntity anchor) {
        String text = question == null ? "" : question;
        String lower = text.toLowerCase(Locale.ROOT);

        Set<Intent> intents = new LinkedHashSet<>();
        if (containsAny(lower, PRICE_WORDS)) intents.add(Intent.PRICE);
        if (containsAny(lower, STOCK_WORDS)) intents.add(Intent.STOCK);
        if (containsAny(lower, SPEC_WORDS)) intents.add(Intent.SPEC);
        if (containsAny(lower, CUSTOM_WORDS)) intents.add(Intent.CUSTOMIZATION);
        if (containsAny(lower, AFTER_SALE_WORDS)) intents.add(Intent.AFTER_SALE);
        if (containsAny(lower, RECOMMEND_WORDS)) intents.add(Intent.RECOMMEND);

        boolean orderIntent = ORDER_INTENT.matcher(text).find() && !containsAny(lower, SEARCH_MARKERS);
        if (orderIntent) intents.add(Intent.ORDER);
        if (intents.isEmpty()) intents.add(Intent.OTHER);

        List<String> unknownFields = new ArrayList<>();
        if (intents.contains(Intent.CUSTOMIZATION) || containsAny(lower, UNKNOWN_FIELD_WORDS_SUB)) {
            if (containsAny(lower, List.of("刻字", "印字", "刻名"))) unknownFields.add("刻字加价与字数上限");
            if (containsAny(lower, List.of("定制", "订制"))) unknownFields.add("定制工期");
            if (containsAny(lower, List.of("工期", "几天", "多久能到", "发货时间"))) unknownFields.add("定制工期");
        }
        if (intents.contains(Intent.AFTER_SALE)) {
            if (containsAny(lower, List.of("运费", "退货运费"))) unknownFields.add("退货运费承担方");
            if (containsAny(lower, List.of("到账", "多久", "几天"))) unknownFields.add("退款到账时限");
        }

        // 有锚点商品时按意图决定是否取商品事实；无锚点（平台不带 product_id 的整店提问）时，
        // 只要问题涉及商品本身（价格/库存/规格/定制/推荐/整店有哪些）就需要整店商品事实。
        boolean needFacts = anchor != null
                ? (intents.contains(Intent.PRICE) || intents.contains(Intent.STOCK)
                    || intents.contains(Intent.SPEC) || intents.contains(Intent.CUSTOMIZATION)
                    || intents.contains(Intent.RECOMMEND))
                : (intents.contains(Intent.PRICE) || intents.contains(Intent.STOCK)
                    || intents.contains(Intent.SPEC) || intents.contains(Intent.CUSTOMIZATION)
                    || intents.contains(Intent.RECOMMEND) || intents.contains(Intent.OTHER));
        boolean needAfterSale = intents.contains(Intent.AFTER_SALE);

        return new Analysis(List.copyOf(intents), subQuestions(text, anchor), needFacts, needAfterSale,
                List.copyOf(unknownFields), orderIntent, "", "rule");
    }

    /** 规则通道的问题拆解：按常见连接词切分，没有连接词时保留整句。 */
    private List<String> subQuestions(String text, ProductEntity anchor) {
        List<String> result = new ArrayList<>();
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return result;
        String[] parts = trimmed.split("[\\s，,、；;？?。！!]+");
        for (String part : parts) {
            String item = part.trim();
            if (!item.isEmpty()) result.add(item);
        }
        if (result.isEmpty()) result.add(trimmed);
        return result;
    }

    // ==================== 小工具 ====================

    private static Intent parseIntent(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return null;
        for (Intent intent : Intent.values()) {
            if (intent.name().toLowerCase(Locale.ROOT).equals(value)) return intent;
        }
        return null;
    }

    private static List<String> strings(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node == null || !node.isArray()) return result;
        for (JsonNode item : node) {
            if (item.isTextual()) {
                String value = item.asText().trim();
                if (!value.isEmpty()) result.add(value);
            }
        }
        return result;
    }

    /** 从模型回复中提取 JSON 对象：优先 ```json 围栏，其次首尾花括号区间。 */
    static String extractJson(String reply) {
        if (reply == null) return null;
        String text = reply.trim();
        int fence = text.indexOf("```");
        if (fence >= 0) {
            int start = text.indexOf('\n', fence);
            int end = text.indexOf("```", fence + 3);
            if (start > 0 && end > start) {
                String inner = text.substring(start + 1, end).trim();
                if (!inner.isEmpty()) text = inner;
            }
        }
        int first = text.indexOf('{');
        int last = text.lastIndexOf('}');
        if (first < 0 || last <= first) return null;
        return text.substring(first, last + 1);
    }

    private static boolean containsAny(String text, List<String> needles) {
        for (String needle : needles) {
            if (text.contains(needle.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }
}
