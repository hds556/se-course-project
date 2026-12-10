package com.coursewise.shopping.agent;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/**
 * 渲染发现文档 / links 时使用的对外基地址。
 *
 * <p>优先取配置 {@code shopping.agent.base-url}（部署公网时填写真实域名，
 * 例如 {@code https://shop.example.com}）；未配置时按当前请求的
 * {@code X-Forwarded-* / scheme / host / port} 推导，保证本地直连也能自洽。
 *
 * <p>推导逻辑刻意<b>忽略</b> {@code server.address=127.0.0.1}：那是监听地址而非访问地址，
 * 若用它拼 endpoints，平台从自己的服务器访问时必然失败。
 */
@Component
public class AgentBaseUrl {

    private final AgentProperties properties;

    public AgentBaseUrl(AgentProperties properties) {
        this.properties = properties;
    }

    public String resolve(HttpServletRequest request) {
        String configured = properties.getBaseUrl();
        if (configured != null && !configured.isBlank()) {
            String trimmed = configured.trim();
            while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
            return trimmed;
        }
        String scheme = firstNonBlank(request.getHeader("X-Forwarded-Proto"), request.getScheme());
        String host = firstNonBlank(request.getHeader("X-Forwarded-Host"), request.getHeader("Host"));
        if (host == null || host.isBlank()) {
            host = request.getServerName();
            int port = request.getServerPort();
            boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                    || ("https".equalsIgnoreCase(scheme) && port == 443);
            if (!defaultPort) host = host + ":" + port;
        }
        return scheme + "://" + host;
    }

    private String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first.trim();
        return second == null ? null : second.trim();
    }
}
