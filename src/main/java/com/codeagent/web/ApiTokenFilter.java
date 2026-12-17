package com.codeagent.web;

import com.codeagent.config.AppProps;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 可选 API 访问令牌：auth-token 为空时完全放行（默认本机单用户，仅回环监听）；
 * 设置后 /api/**（/api/health 除外）需 Authorization: Bearer &lt;token&gt;，SSE 可用 ?token=。
 */
@Component
public class ApiTokenFilter extends OncePerRequestFilter {

    private final AppProps props;

    public ApiTokenFilter(AppProps props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        String expected = props.getAuthToken();
        if (expected == null || expected.isBlank()) {
            chain.doFilter(req, resp);
            return;
        }
        String uri = req.getRequestURI();
        if (!uri.startsWith("/api/") || "/api/health".equals(uri) || "OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(req, resp);
            return;
        }
        String presented = extractToken(req);
        if (presented != null && constantTimeEquals(presented.trim(), expected.trim())) {
            chain.doFilter(req, resp);
            return;
        }
        resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"缺少或无效的访问令牌\"}");
    }

    private static String extractToken(HttpServletRequest req) {
        String auth = req.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7);
        }
        return req.getParameter("token");
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
