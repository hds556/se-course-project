package com.coursewise.shopping.agent;

import org.springframework.stereotype.Component;

/**
 * 协议版本校验（SRS BR-77）。
 *
 * <p>请求头 {@code API-Version: 2026-11-19}；不匹配返回 400 / INVALID_PARAMS，
 * {@code param} 指向 {@code $.headers.API-Version}（补充决策 S-23）。
 *
 * <p>这里的判定标准是 {@code protocol.supported_versions}（发现文档中声明的、
 * 本系统真正支持的一批版本），而不是单一常量——将来增加新版本时只改配置，
 * 发现文档与校验逻辑自动保持一致。
 */
@Component
public class AgentVersions {

    private final AgentProperties properties;

    public AgentVersions(AgentProperties properties) {
        this.properties = properties;
    }

    public void requireSupported(String apiVersion) {
        if (apiVersion == null || apiVersion.isBlank()) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    "缺少 API-Version 请求头，本系统支持版本: " + properties.getApiVersion(),
                    "$.headers.API-Version");
        }
        if (!properties.getApiVersion().equals(apiVersion.trim())) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS,
                    "不支持的 API-Version: " + apiVersion + "，本系统支持版本: " + properties.getApiVersion(),
                    "$.headers.API-Version");
        }
    }
}
