package com.coursewise.shopping.agent;

import com.coursewise.shopping.domain.ProductEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 商家智能体流水线第二步：<b>作答</b>（Composer）。
 *
 * <p>输入是 {@link QuestionAnalyzer.Analysis}（第一步的结构化分析结果）与定向证据，
 * 任务是逐条目问题给出答案，而不是重新理解一遍原始问题。
 *
 * <p><b>后置校验（BR-93 不得编造）</b>：模型答完后在这里做一次代码级检查——
 * 如果答案里出现系统明确没有记录的字段的具体数字（刻字加价 / 定制工期天数 / 退款到账天数），
 * 判定为编造，直接替换为安全答复，不把可疑数字发给平台智能体。
 */
@Component
public class AnswerComposer {

    private static final Logger log = LoggerFactory.getLogger(AnswerComposer.class);

    /**
     * 系统级售后口径：取自 Web 端真实功能（OrderService 取消规则 + AfterSaleService 申请/处理流程），
     * 属于「feed 覆盖不到的深度信息」，不能由商品事实推导，因此单独维护在这里下发。
     */
    static final String AFTER_SALE_POLICY =
            "售后规则：订单开始发货之前，顾客可直接取消订单（已支付订单按原支付渠道原路退款）；"
                    + "订单开始发货之后（订单状态为已发货或已完成），可针对订单里的某一件商品申请售后，"
                    + "需填写 1~128 字标题并说明问题，可上传最多 9 张图片；"
                    + "卖家处理售后时可选择「仅退款」「退货退款」或「换货」，同意后按原渠道退款、必要时退回库存。"
                    + "退货运费由谁承担、退款多久到账系统没有固定口径，需与卖家协商确认。";

    /** 系统完全没有记录的信息清单（任何情况下不得给出具体数字）。 */
    static final String UNKNOWN_FIELDS_NOTE =
            "刻字字数上限、刻字加价金额、定制工期、退货运费承担方、退款到账时限";

    /**
     * 定制类（刻字/加价/工期）的统一口径：系统确实没有这项政策记录，
     * 但答复不能只有一句「查不到」，要给顾客可执行的下一步，也不能像在说“绝对不支持”。
     */
    static final String CUSTOMIZATION_POLICY =
            "关于刻字/定制的加价与工期，系统里没有记录这项政策，我不能给出具体金额和天数（避免给您错误信息）。"
                    + "建议您直接联系卖家确认是否支持刻字以及具体如何收费、多久能做；"
                    + "如果卖家确认可以做，会由卖家和您单独沟通安排。";

    /**
     * 整店模式下注入商品事实的总字符预算（防止店铺规模扩大后撑爆上下文）。
     * 这是 token/耗时保护，不是「只取几件」的业务限制；当前店铺商品远小于此预算，会全部注入。
     */
    static final int MAX_STORE_CHARS = 8000;

    /** 编造检测：未知字段后跟具体数字/单位。 */
    private static final java.util.regex.Pattern FABRICATION = java.util.regex.Pattern.compile(
            "(刻字|定制|刻名)[^。；，,]{0,12}(加价|收费|价格|费用|需|要)[^。；，,]{0,8}(\\d|[一二两三四五六七八九十]+)\\s*(元|块|角|分)"
                    + "|(工期|制作周期|发货时间)[^。；，,]{0,10}(\\d|[一二两三四五六七八九十]+)\\s*(天|日|小时|个工作日)"
                    + "|(退款|到账)[^。；，,]{0,10}(\\d|[一二两三四五六七八九十]+)\\s*(天|日|小时|个工作日)");

    private static final String SAFE_FABRICATION_REPLY =
            "关于刻字、定制的加价与工期，以及退货运费承担方、退款到账时限，"
                    + "系统里没有记录固定口径，建议您直接咨询卖家确认，我这边不能给您编造数字。";

    private static final String SYSTEM_PROMPT = """
            你是一个中国电商店铺的客服智能体，只负责商品答疑，不承担下单。
            系统已经帮你做好了【问题分析】——顾客问了哪几件事、每件事是什么意图，
            以及本次对应的【证据】。你只需要依据证据逐条回答，不要再自行猜测或扩展。

            必须严格遵守以下规则：
            0) 按【问题分析】里的 sub_questions 逐条回答，每一条都要答，不许漏答；
               例如问了「多少钱、容量多大」，价格和容量都要给出。
            1) 价格、可售库存、是否在售，一律以【证据】里的商品事实为准，必须直接说出具体数值，绝不能说查不到。
            2) 尺寸、重量、材质、容量、功能等参数，只能引用【证据】中「卖家填写的规格参数」字段的原文。
               该字段里写了哪一项就直接复述哪一项；确实完全没有时，才回答「卖家没有提供该信息，建议咨询卖家」，
               严禁自行编造数字。
            3) 售后流程按【证据】里的售后政策回答；退货运费、退款到账时限系统没有固定口径，
               必须说明需与卖家协商，不得编造具体天数或金额。
            4) 刻字、定制等加价与工期，系统完全没有记录，但不要让顾客觉得「没有答案」：
               明确说明「系统里没有记录这项政策，无法给出准确金额/天数」，
               并给出可执行下一步——建议顾客直接联系卖家确认是否支持刻字、如何收费、多久能做；
               可以补充「若卖家确认可以做，会由卖家与您单独沟通安排」。
               绝不能给出任何金额、天数、字数等具体数字，也不要断言「不支持刻字」。
            5) 如果【问题分析】的 order_intent 为 true，必须明确说明你不承担下单，请回到平台智能体完成下单。
            6) 回答简洁、口语化，使用简体中文，不要输出商品 ID 列表，也不要提及不存在的商品。
            7) 【证据】里没有出现的信息，一律视为系统没有记录，但说「没记录」时要给出下一步（联系卖家），
               不要只丢一句「查不到」就结束。
            """;

    private final DeepSeekChatClient llm;
    private final AgentProperties properties;
    private final AgentProductFeed feed;

    public AnswerComposer(DeepSeekChatClient llm, AgentProperties properties, AgentProductFeed feed) {
        this.llm = llm;
        this.properties = properties;
        this.feed = feed;
    }

    /**
     * 依据分析结果与证据作答。
     *
     * @param question 原始问题（仅作为展示给模型的上下文，分析结果才是主线）
     * @param analysis 第一步分析结果
     * @param anchor   锚定商品（可为 null）
     * @param relevant 相关商品（定向证据，最多 3 个）
     */
    public String compose(String question, QuestionAnalyzer.Analysis analysis,
                          ProductEntity anchor, List<ProductEntity> relevant) {
        if (!llm.configured()) {
            return ruleCompose(question, analysis, anchor, relevant);
        }
        try {
            String answer = askModel(question, analysis, anchor, relevant);
            if (answer == null || answer.isBlank()) {
                return ruleCompose(question, analysis, anchor, relevant);
            }
            // 防幻觉校验：答案里点名了证据中不存在的商品名 → 用真实数据的规则答复替换
            if (guardHallucinatedProducts(answer, anchor, relevant)) {
                return ruleCompose(question, analysis, anchor, relevant);
            }
            return guardFabrication(answer);
        } catch (RuntimeException e) {
            log.debug("作答大模型通道失败，降级规则作答: {}", e.getMessage());
            return ruleCompose(question, analysis, anchor, relevant);
        }
    }

    // ==================== 大模型通道 ====================

    private String askModel(String question, QuestionAnalyzer.Analysis analysis,
                            ProductEntity anchor, List<ProductEntity> relevant) {
        StringBuilder system = new StringBuilder(SYSTEM_PROMPT).append('\n');
        system.append("【问题分析】\n");
        system.append("intents: ").append(analysis.intents()).append('\n');
        system.append("sub_questions: ").append(analysis.subQuestions()).append('\n');
        system.append("need_product_facts: ").append(analysis.needProductFacts()).append('\n');
        system.append("need_after_sale_policy: ").append(analysis.needAfterSalePolicy()).append('\n');
        system.append("unknown_fields: ").append(analysis.unknownFields()).append('\n');
        system.append("order_intent: ").append(analysis.orderIntent()).append('\n');

        system.append("\n【证据】\n");
        // 无锚点（平台未带 product_id）时，商品事实来自整店可发现商品快照，而不是单件商品；
        // 但如果问题里点了某款商品的名字（relevant 非空），则优先用那几件商品，避免整店清单淹没重点。
        boolean storeMode = anchor == null && relevant.isEmpty();
        if (storeMode) {
            List<ProductEntity> storefront = storeFacts();
            if (storefront.isEmpty()) {
                system.append("（本店暂无可发现商品，无法回答具体商品问题）\n");
            } else {
                system.append("【本店可发现商品】共 ").append(feed.allDiscoverable().size())
                        .append(" 件：\n");
                for (ProductEntity product : storefront) {
                    system.append("---\n").append(feed.promptBlock(product));
                }
            }
        } else if (analysis.needProductFacts() || !relevant.isEmpty()) {
            if (relevant.isEmpty()) {
                system.append("（无商品事实：本次问题未关联任何在售商品，或该商品在系统中不存在）\n");
            } else {
                for (ProductEntity product : relevant) {
                    system.append("---\n").append(feed.promptBlock(product));
                }
            }
        }
        if (analysis.needAfterSalePolicy()) {
            system.append("【售后政策】").append(AFTER_SALE_POLICY).append('\n');
        }
        system.append("【系统未记录的信息】").append(UNKNOWN_FIELDS_NOTE)
                .append("。这些必须如实回答「系统里没有记录，建议咨询卖家」，不得给出具体数字。\n");

        List<DeepSeekChatClient.Message> messages = new ArrayList<>();
        messages.add(new DeepSeekChatClient.Message("system", system.toString()));
        if (anchor != null) {
            messages.add(new DeepSeekChatClient.Message("user",
                    "顾客就我店商品「" + anchor.getName() + "」（商品ID " + anchor.getId()
                            + "）提问：" + question));
        } else {
            messages.add(new DeepSeekChatClient.Message("user", "顾客提问：" + question));
        }
        return llm.complete(messages, properties.getLlm().getAnswerTimeout(), null);
    }

    /**
     * 整店模式下注入的商品事实：<b>全部</b>可发现商品（按 id 稳定排序）。
     * 文档（教师 wiki《Agent 智能体架构升级需求》《接入协议》）并未限制件数，
     * 因此不再截断；为防店铺商品规模扩大后撑爆上下文，只做总字符预算保护。
     */
    private List<ProductEntity> storeFacts() {
        List<ProductEntity> all = new ArrayList<>(feed.allDiscoverable());
        all.sort(java.util.Comparator.comparing(ProductEntity::getId));
        List<ProductEntity> result = new ArrayList<>();
        int budget = MAX_STORE_CHARS;
        for (ProductEntity product : all) {
            String block = feed.promptBlock(product);
            if (!result.isEmpty() && block.length() > budget) break;
            result.add(product);
            budget -= Math.min(budget, block.length());
        }
        return result;
    }

    // ==================== 规则作答（无 key / 模型失败降级） ====================

    /**
     * 依据分析结果直接拼规则答案：不经过模型，只引用系统里真实存在的字段。
     * 与旧版 retrieveAnswer 的行为保持一致，供无 key 部署与模型失败时兜底。
     */
    String ruleCompose(String question, QuestionAnalyzer.Analysis analysis,
                       ProductEntity anchor, List<ProductEntity> relevant) {
        if (anchor == null) {
            // 整店模式：没有锚定到具体商品，但仍可基于本店可发现商品作答。
            String storeList = storeListing();
            if (storeList.isBlank()) {
                return "抱歉，本店目前没有可发现商品，无法回答具体商品问题。" +
                        "（我这边只能基于本店已上架商品的真实信息作答）";
            }
            StringBuilder sb = new StringBuilder();
            if (analysis.has(QuestionAnalyzer.Intent.AFTER_SALE)) sb.append(AFTER_SALE_POLICY);
            if (analysis.has(QuestionAnalyzer.Intent.CUSTOMIZATION)) {
                sb.append(CUSTOMIZATION_POLICY);
            }
            if (analysis.has(QuestionAnalyzer.Intent.PRICE) || analysis.has(QuestionAnalyzer.Intent.STOCK)
                    || analysis.has(QuestionAnalyzer.Intent.SPEC) || analysis.has(QuestionAnalyzer.Intent.RECOMMEND)
                    || analysis.has(QuestionAnalyzer.Intent.OTHER) || sb.length() == 0) {
                sb.append("本店目前在售商品有：").append(storeList)
                        .append("。想了解其中哪一款的详情？");
            }
            return sb.toString();
        }

        StringBuilder sb = new StringBuilder();
        boolean offline = !anchor.isBuyable() || anchor.getStock() == null || anchor.getStock() <= 0;
        if (offline) {
            sb.append("这款商品「").append(anchor.getName()).append("」目前已停止销售或库存为 0，暂时无法购买。");
        }
        // 证据只在「确实需要商品参数」的意图下展开：定制/售后/纯推荐不该复读商品描述。
        if (analysis.has(QuestionAnalyzer.Intent.SPEC)) {
            String description = feed.plainDescription(anchor, 400);
            if (description.isBlank()) {
                sb.append("卖家没有在商品描述里填写具体参数，系统里查不到，建议直接咨询卖家。");
            } else {
                sb.append("商品描述原文：").append(description).append(' ');
                sb.append("描述里没写到的参数，系统里查不到，建议以卖家确认为准。");
            }
        }
        if (analysis.has(QuestionAnalyzer.Intent.PRICE)) {
            sb.append("「").append(anchor.getName()).append("」当前售价 ").append(yuan(anchor.getPriceCents())).append("。");
        }
        if (analysis.has(QuestionAnalyzer.Intent.STOCK)) {
            if (!offline) sb.append("当前可售库存 ").append(anchor.getStock()).append(" 件。");
        }
        if (analysis.has(QuestionAnalyzer.Intent.CUSTOMIZATION)) {
            // 定制类（刻字/加价/工期）系统没有记录，给统一可执行口径
            sb.append(CUSTOMIZATION_POLICY);
        }
        if (analysis.has(QuestionAnalyzer.Intent.AFTER_SALE)) {
            sb.append(AFTER_SALE_POLICY);
        }
        if (analysis.has(QuestionAnalyzer.Intent.RECOMMEND)) {
            String candidates = recommendCandidates(anchor);
            if (candidates.isBlank()) {
                sb.append("本店暂无可推荐的类似商品，您可以回商城看看其他在售商品。");
            } else {
                sb.append("本店这几款也可以看看：").append(candidates).append("。");
            }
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

    /**
     * 规则作答下的整店清单：从 feed 的可发现全集里列出全部在售商品（按 id 稳定排序）。
     */
    private String storeListing() {
        List<ProductEntity> all = new ArrayList<>(feed.allDiscoverable());
        all.sort(java.util.Comparator.comparing(ProductEntity::getId));
        if (all.isEmpty()) return "";
        return all.stream()
                .map(p -> p.getName() + "（" + yuan(p.getPriceCents()) + "）")
                .collect(java.util.stream.Collectors.joining("；"));
    }

    /**
     * 规则作答下的推荐候选：从 feed 的「可发现全集」里取真实在售商品（排除当前商品，最多 3 个）。
     * 直接取全集而不是 relevant，是因为推荐问题常不含商品名关键词，relevant 会为空。
     */
    private String recommendCandidates(ProductEntity anchor) {
        List<ProductEntity> candidates = new ArrayList<>();
        for (ProductEntity product : feed.allDiscoverable()) {
            if (product.getId() == null || product.getId().equals(anchor.getId())) continue;
            if (product.getName() == null || product.getName().isBlank()) continue;
            candidates.add(product);
        }
        if (candidates.isEmpty()) return "";
        candidates.sort(java.util.Comparator.comparing(ProductEntity::getId));
        int limit = Math.min(3, candidates.size());
        return candidates.subList(0, limit).stream()
                .map(p -> p.getName() + "（" + yuan(p.getPriceCents()) + "）")
                .collect(java.util.stream.Collectors.joining("；"));
    }

    /**
     * 检测答案里是否点名了证据中不存在的商品名（模型常见的幻觉：自己编一款「真空保温杯 600ml」）。
     *
     * <p>只检查「商品名 + 容量/重量规格」形态，且该片段必须不是真实商品名；
     * 真实商品名自然出现在句子里不会被误判。
     *
     * @return true 表示存在疑似编造的商品名，上层应改用真实数据的规则答复
     */
    private boolean guardHallucinatedProducts(String answer, ProductEntity anchor, List<ProductEntity> relevant) {
        if (answer == null || answer.isBlank()) return false;
        java.util.regex.Matcher matcher = PRODUCT_SHAPE.matcher(answer);
        while (matcher.find()) {
            String name = matcher.group().trim();
            if (name.length() <= 2) continue;
            // 只有「以品类词结尾」的片段才像商品名（排除「保温 500ml」这类普通描述）
            if (!endsWithCategoryPrefix(name)) continue;
            if (!matchesKnown(name, anchor, relevant)) {
                log.debug("答案提及不存在的商品名「{}」，改写为真实数据答复: {}", name, answer);
                return true;
            }
        }
        return false;
    }

    /** 片段中「品类词」应位于规格数字之前：如 真空保温杯 600ml 中「杯」在数字前。 */
    private boolean endsWithCategoryPrefix(String fragment) {
        String withoutUnit = fragment.replaceAll("\\s*\\d+\\s*(?:ml|mL|ML|g|cm|L)$", "");
        return endsWithCategory(withoutUnit);
    }

    /** 「品类词 + 规格数字」形态，如 真空保温杯 600ml / 陶瓷马克杯 350ml。 */
    private static final java.util.regex.Pattern PRODUCT_SHAPE = java.util.regex.Pattern.compile(
            "[\\p{IsHan}]{2,10}\\s*\\d+\\s*(?:ml|mL|ML|g|cm|L)");

    /** 商品名里常见的品类词：只有片段以其中某个结尾才当作「商品名」，避免误判「保温 500ml」。 */
    private static final java.util.regex.Pattern PRODUCT_CATEGORY = java.util.regex.Pattern.compile(
            "(杯|壶|箱|包|笔|书|机|屏|垫|套|衣|鞋|灯|架|碗|盘|筷|勺|刀|锅|瓶|罐|盒|袋|伞|表|镜|枕|毯)$");

    private static boolean endsWithCategory(String name) {
        return PRODUCT_CATEGORY.matcher(name).find();
    }

    private boolean matchesKnown(String fragment, ProductEntity anchor, List<ProductEntity> relevant) {
        if (anchor != null && anchor.getName() != null && anchor.getName().contains(fragment)) return true;
        for (ProductEntity product : relevant) {
            if (product.getName() != null && product.getName().contains(fragment)) return true;
        }
        for (ProductEntity product : feed.allDiscoverable()) {
            if (product.getName() != null && product.getName().contains(fragment)) return true;
        }
        return false;
    }

    /** 粗略判断是否在描述商品：包含常见品类词或规格单位，且不是「售后政策」等系统名词。 */
    private boolean looksLikeProductName(String name) {
        if (name.contains("售后") || name.contains("政策") || name.contains("备注")) return false;
        return name.matches(".*(ml|g|cm|L|杯|壶|箱|包|笔|书|卡|屏|机|垫|套|衣|鞋|灯|架).*");
    }

    // ==================== 后置校验（BR-93） ====================

    /**
     * 检查模型答案是否编造了系统未记录字段的具体数字；命中则替换为安全答复。
     * 只在「确实没有相关记录」的字段上拦截，避免误伤价格/库存等真实数字。
     */
    String guardFabrication(String answer) {
        if (answer == null || answer.isBlank()) return SAFE_FABRICATION_REPLY;
        if (FABRICATION.matcher(answer).find()) {
            log.debug("答案涉嫌编造未知字段的具体数字，已替换: {}", answer);
            return SAFE_FABRICATION_REPLY;
        }
        return answer;
    }

    // ==================== 小工具 ====================

    private String yuan(long cents) {
        return String.format(java.util.Locale.ROOT, "%.2f 元", cents / 100.0d);
    }
}
