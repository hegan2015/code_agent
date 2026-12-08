package com.codeagent.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** 慢请求留痕：SSE 长连接与静态资源不算，只盯「本该很快却没回」的接口。 */
@Component
public class RequestLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.endsWith("/events") || uri.startsWith("/static/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        int status = 0;
        try {
            chain.doFilter(req, resp);
            status = resp.getStatus();
        } finally {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            if (ms >= 2000) {
                log.warn("http slow method={} path={} status={} duration_ms={}",
                        req.getMethod(), req.getRequestURI(), status, ms);
            }
        }
    }
}
