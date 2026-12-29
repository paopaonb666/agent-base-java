package io.github.paopaonb666.agentbase.entrypoints.server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.paopaonb666.agentbase.extensions.Observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RequestIdFilter traceparent/MDC 与 MetricsFilter 慢请求告警。 */
class WebFiltersTraceTest {

    @Test
    void requestIdFilterPropagatesTraceparentAndRestoresMdc() throws Exception {
        String trace = "0123456789abcdef0123456789abcdef";
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/v1/agents/chat/invoke");
        req.addHeader("X-Request-ID", "rid-1");
        req.addHeader("traceparent", "00-" + trace + "-0123456789abcdef-01");
        req.addHeader("X-User-Id", "alice");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicReference<String> seenRid = new AtomicReference<>();
        AtomicReference<String> seenTrace = new AtomicReference<>();
        AtomicReference<String> seenUser = new AtomicReference<>();
        new WebFilters.RequestIdFilter().doFilter(req, resp, (rq, rs) -> {
            seenRid.set(Observability.requestId());
            seenTrace.set(Observability.traceId());
            seenUser.set(org.slf4j.MDC.get(Observability.USER_ID_KEY));
        });
        assertEquals("rid-1", resp.getHeader("X-Request-ID"));
        assertEquals(trace, resp.getHeader("X-Trace-Id"));
        assertEquals("rid-1", seenRid.get());
        assertEquals(trace, seenTrace.get());
        assertEquals("alice", seenUser.get());
        assertNull(org.slf4j.MDC.get(Observability.REQUEST_ID_KEY));
        assertNull(org.slf4j.MDC.get(Observability.TRACE_ID_KEY));
        assertNull(org.slf4j.MDC.get(Observability.USER_ID_KEY));
    }

    @Test
    void requestIdFilterGeneratesIdsWhenHeadersInvalid() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/health");
        req.addHeader("X-Request-ID", "bad id!");
        req.addHeader("traceparent", "garbage");
        req.addHeader("X-User-Id", "bad user!");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        new WebFilters.RequestIdFilter().doFilter(req, resp, (rq, rs) -> { });
        String rid = resp.getHeader("X-Request-ID");
        String trace = resp.getHeader("X-Trace-Id");
        assertTrue(rid != null && rid.matches("[0-9a-f]{12}"), String.valueOf(rid));
        assertTrue(trace != null && trace.matches("[0-9a-f]{32}"), String.valueOf(trace));
    }

    @Test
    void metricsFilterWarnsOnSlowRequestButSkipsSse() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(WebFilters.MetricsFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletRequest slow = new MockHttpServletRequest("GET", "/v1/slow");
            slow.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                    "/v1/slow");
            MockHttpServletResponse slowResp = new MockHttpServletResponse();
            new WebFilters.MetricsFilter(0.001).doFilter(slow, slowResp, (rq, rs) -> {
                try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            List<String> messages = new ArrayList<>();
            for (ILoggingEvent event : appender.list) {
                messages.add(event.getFormattedMessage());
            }
            assertTrue(messages.stream().anyMatch(m -> m.contains("slow request")
                    && m.contains("route=/v1/slow")), messages.toString());

            appender.list.clear();
            MockHttpServletRequest sse = new MockHttpServletRequest("GET", "/v1/agents/chat/stream");
            sse.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                    "/v1/agents/chat/stream");
            MockHttpServletResponse sseResp = new MockHttpServletResponse();
            sseResp.setContentType("text/event-stream");
            new WebFilters.MetricsFilter(0.001).doFilter(sse, sseResp, (rq, rs) -> {
                try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertFalse(appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains("slow request")),
                    "SSE 长连接不按慢请求告警");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
