package com.teamfourpixels.deepreaderbackend.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceContextFilter extends OncePerRequestFilter {

    private static final Pattern TRACE_ID = Pattern.compile(
            "(?i)[0-9a-f]{16}|[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern SPAN_ID = Pattern.compile("(?i)[0-9a-f]{16}");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = request.getHeader("X-B3-TraceId");
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            traceId = request.getHeader("X-Trace-Id");
        }
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        String spanId = request.getHeader("X-B3-SpanId");
        if (spanId == null || !SPAN_ID.matcher(spanId).matches()) {
            spanId = request.getHeader("X-Span-Id");
        }
        if (spanId == null || !SPAN_ID.matcher(spanId).matches()) {
            spanId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }

        try {
            MDC.put("trace_id", traceId);
            MDC.put("span_id", spanId);
            MDC.put("http_method", request.getMethod());

            response.setHeader("X-Trace-Id", traceId);
            response.setHeader("X-Span-Id", spanId);

            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }
}
