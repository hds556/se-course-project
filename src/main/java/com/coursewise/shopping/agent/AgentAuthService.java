package com.coursewise.shopping.agent;

import org.springframework.stereotype.Component;

/**
 * 智能体接口的 Bearer 鉴权（SRS BR-75）。
 *
 * <p>feed / Cart / Checkout / chat 全部要求 {@code Authorization: Bearer <key>}；
 * 缺失、格式错误或 key 不匹配一律 401 / UNAUTHORIZED。发现文档走独立控制器，不经此处。
 *
 * <p>key 只从配置读入，代码库中不出现任何明文（§8 安全性）。比较用常量时间算法，
 * 避免通过响应时间差逐字节猜出 key。
 */
@Component
public class AgentAuthService {

    private final AgentProperties properties;

    public AgentAuthService(AgentProperties properties) {
        this.properties = properties;
    }

    public void requireAgent(String authorization) {
        String token = extractToken(authorization);
        if (token == null) {
            throw new AgentException(AgentErrorCode.UNAUTHORIZED,
                    "缺少或格式错误的 Authorization 头，应为 Bearer <key>", "header.Authorization");
        }
        if (!matchesAny(token)) {
            throw new AgentException(AgentErrorCode.UNAUTHORIZED, "无效的 API Key", "header.Authorization");
        }
    }

    /** 从 {@code Bearer xxx} 中取出 key，不做任何其他宽松解析（不接受裸 key、Basic 等）。 */
    private String extractToken(String authorization) {
        if (authorization == null) return null;
        String value = authorization.trim();
        if (value.length() <= 7 || !value.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = value.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private boolean matchesAny(String token) {
        boolean matched = false;
        byte[] presented = token.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (String key : properties.getApiKeys()) {
            if (key == null || key.isBlank()) continue;
            // 不在循环内提前 break，保持比较次数与配置长度无关
            matched |= java.security.MessageDigest.isEqual(
                    presented, key.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return matched;
    }
}
