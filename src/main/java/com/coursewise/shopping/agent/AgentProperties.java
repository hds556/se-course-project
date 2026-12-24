package com.coursewise.shopping.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 智能体接入配置（SRS §8 鉴权要求：key 由实现侧生成并登记平台，<b>不得以明文写入代码库</b>）。
 *
 * <p>所有取值都从配置 / 环境变量读取，源码中不出现任何真实凭证：
 * <ul>
 *   <li>{@code SHOP_AGENT_API_KEY}：平台调用本系统时使用的 Bearer key（可逗号分隔配置多个，便于轮换）。</li>
 *   <li>{@code SHOP_AGENT_BASE_URL}：对外可访问的基地址，用于渲染发现文档 endpoints（公网部署时必填）。</li>
 *   <li>{@code SHOP_LLM_API_KEY}：硅基流动 API key；为空时 chat 走内置检索式兜底，不影响其他端点。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "shopping.agent")
public class AgentProperties {

    /** 对外基地址，如 https://shop.example.com。留空则按当前请求的 scheme/host/port 推导。 */
    private String baseUrl = "";

    /** 允许调用智能体接口的 Bearer key 列表；为空表示未配置，所有请求一律 401。 */
    private List<String> apiKeys = new ArrayList<>();

    /** 协议版本（BR-77）。 */
    private String apiVersion = "2026-11-19";

    /** feed 默认页大小与上限（BR-91）。 */
    private int feedDefaultSize = 50;
    private int feedMaxSize = 100;

    /** 商家智能体回答最多涉及的历史对话条数，防止请求体膨胀。 */
    private int chatHistoryLimit = 10;

    /** 商家智能体是否启用两阶段流水线（第一步问题分析 + 第二步作答）。 */
    private boolean pipelineEnabled = true;

    private final Llm llm = new Llm();

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public List<String> getApiKeys() { return apiKeys; }
    public void setApiKeys(List<String> apiKeys) { this.apiKeys = apiKeys == null ? new ArrayList<>() : apiKeys; }

    public String getApiVersion() { return apiVersion; }
    public void setApiVersion(String apiVersion) { this.apiVersion = apiVersion; }

    public int getFeedDefaultSize() { return feedDefaultSize; }
    public void setFeedDefaultSize(int value) { this.feedDefaultSize = value; }

    public int getFeedMaxSize() { return feedMaxSize; }
    public void setFeedMaxSize(int value) { this.feedMaxSize = value; }

    public int getChatHistoryLimit() { return chatHistoryLimit; }
    public void setChatHistoryLimit(int value) { this.chatHistoryLimit = value; }

    public boolean isPipelineEnabled() { return pipelineEnabled; }
    public void setPipelineEnabled(boolean value) { this.pipelineEnabled = value; }

    public Llm getLlm() { return llm; }

    /**
     * 大模型接入参数（SRS §2.3-7：必须使用国产大模型，推荐 DeepSeek）。
     *
     * <p>默认指向硅基流动的 OpenAI 兼容接口，模型为 {@code Qwen/Qwen2.5-7B-Instruct}（国产通义千问）。
     * 只需替换 baseUrl / model 即可换用 DeepSeek 等其他国产模型，业务代码无需改动。
     */
    public static class Llm {
        private String baseUrl = "https://api.siliconflow.cn/v1";
        private String model = "Qwen/Qwen2.5-7B-Instruct";
        private String apiKey = "";
        /** chat 整体超时（BR-95：建议 ≤ 10 秒；超时按 500 处理）。 */
        private Duration timeout = Duration.ofSeconds(9);
        /** 上游连接超时。 */
        private Duration connectTimeout = Duration.ofSeconds(3);
        private double temperature = 0.2;
        private int maxTokens = 800;
        /** 第一步「问题分析」的单次超时；分析失败立即回退规则分析，不拖累总预算（BR-95 ≤ 10s）。 */
        private Duration analyzeTimeout = Duration.ofSeconds(3);
        /** 第二步「组织回答」的单次超时；与分析超时之和须小于 BR-95 的 10 秒。 */
        private Duration answerTimeout = Duration.ofSeconds(6);

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }

        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration timeout) { this.timeout = timeout; }

        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration value) { this.connectTimeout = value; }

        public double getTemperature() { return temperature; }
        public void setTemperature(double value) { this.temperature = value; }

        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int value) { this.maxTokens = value; }

        public Duration getAnalyzeTimeout() { return analyzeTimeout; }
        public void setAnalyzeTimeout(Duration value) { this.analyzeTimeout = value; }

        public Duration getAnswerTimeout() { return answerTimeout; }
        public void setAnswerTimeout(Duration value) { this.answerTimeout = value; }

        /** 是否已配置可用 key；未配置时 chat 降级为内置检索式回答。 */
        public boolean configured() {
            return apiKey != null && !apiKey.isBlank();
        }
    }
}
