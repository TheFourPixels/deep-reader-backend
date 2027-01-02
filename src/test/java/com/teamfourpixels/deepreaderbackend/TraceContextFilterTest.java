package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.config.TraceContextFilter;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.ServletException;

import static org.assertj.core.api.Assertions.*;

class TraceContextFilterTest {
    @Test
    void clearsContextAfterFailureAndRejectsArbitraryTraceText() throws Exception {
        var filter = new TraceContextFilter();
        var first = new MockHttpServletRequest();
        var firstResponse = new MockHttpServletResponse();
        first.addHeader("X-B3-TraceId", "abc123abc123abc1");
        assertThatThrownBy(() -> filter.doFilter(first, firstResponse, (request, response) -> {
            assertThat(MDC.get("trace_id")).isEqualTo("abc123abc123abc1");
            throw new ServletException("test failure");
        })).isInstanceOf(ServletException.class);
        assertThat(MDC.get("trace_id")).isNull();
        assertThat(firstResponse.getHeader("X-Trace-Id")).isEqualTo("abc123abc123abc1");

        var second = new MockHttpServletRequest();
        var secondResponse = new MockHttpServletResponse();
        second.addHeader("X-Trace-Id", "private-text-in-header");
        filter.doFilter(second, secondResponse, (request, response) ->
                assertThat(MDC.get("trace_id")).matches("[a-f0-9]{32}"));
        assertThat(secondResponse.getHeader("X-Trace-Id")).matches("[a-f0-9]{32}");
        assertThat(MDC.get("trace_id")).isNull();
    }
}
