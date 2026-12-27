package com.coursewise.shopping.agent;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 平台接入接口的访问日志：记录方法、路径、状态码与耗时。
 *
 * <p>用途：平台「确认下单」等外部调用偶发上游网关超时（如 Cloudflare 524）时，
 * 用于判定请求是否到达本服务、以及本服务耗时；只覆盖智能体协议路径，不记录请求体等敏感数据。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AgentAccessLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger("agent.access");

    private static boolean isAgentPath(String path) {
        if (path == null) return false;
        return path.startsWith("/api/agent/")
                || path.equals("/carts") || path.startsWith("/carts/")
                || path.equals("/checkout_sessions") || path.startsWith("/checkout_sessions/")
                || path.equals("/.well-known/acp.json");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!isAgentPath(path)) {
            chain.doFilter(request, response);
            return;
        }
        long start = System.currentTimeMillis();
        try {
            chain.doFilter(request, response);
        } finally {
            long cost = System.currentTimeMillis() - start;
            log.info("{} {} -> {} ({} ms) idem={}",
                    request.getMethod(), path, response.getStatus(), cost,
                    request.getHeader("Idempotency-Key") == null ? "-" : "yes");
        }
    }
}
