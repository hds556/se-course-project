package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * C 的 #14343 最近浏览记录 {@code GET /api/agent/recent-views}。
 *
 * <p>沿用商品 feed 的协议约定：要求 Bearer（BR-75）与 API-Version（BR-77），
 * 非法参数统一由 {@link AgentErrors} 渲染为 BR-80 四字段错误对象。
 * 商品字段与 feed 同源（{@link AgentProductFeed#view}），避免两套口径。
 */
@RestController
@RequestMapping("/api/agent")
public class RecentViewsController {

    private final AgentAuthService auth;
    private final AgentVersions versions;
    private final RecentViewsService recent;

    public RecentViewsController(AgentAuthService auth, AgentVersions versions, RecentViewsService recent) {
        this.auth = auth;
        this.versions = versions;
        this.recent = recent;
    }

    @GetMapping(value = "/recent-views", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode recentViews(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestHeader(name = "API-Version", required = false) String apiVersion,
            @RequestParam(name = "email", required = false) String email,
            // 用 String 接收再自行解析，避免 Spring 转换异常被 Web 端错误处理器渲染成 {error}
            @RequestParam(name = "limit", required = false) String limit) {

        auth.requireAgent(authorization);
        versions.requireSupported(apiVersion);
        return recent.recent(email, parseOptionalLimit(limit));
    }

    private Integer parseOptionalLimit(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            throw new AgentException(AgentErrorCode.INVALID_PARAMS, "limit 必须为正整数", "query.limit");
        }
    }
}
