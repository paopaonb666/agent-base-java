package io.github.paopaonb666.agentbase.extensions;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.MDC;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP4 条目 94：W3C traceparent 解析、trace id 生成与 JSON 日志字段。 */
class ObservabilityTraceTest {

    @Test
    void parseTraceparentAcceptsValidW3cHeader() {
        String trace = "0123456789abcdef0123456789abcdef";
        assertEquals(trace, Observability.parseTraceparent(
                "00-" + trace + "-0123456789abcdef-01"));
        assertEquals(trace, Observability.parseTraceparent(
                " 00-0123456789ABCDEF0123456789ABCDEF-0123456789ABCDEF-00 "));
    }

    @Test
    void parseTraceparentRejectsMalformedOrZeroIds() {
        assertEquals("", Observability.parseTraceparent(null));
        assertEquals("", Observability.parseTraceparent(""));
        assertEquals("", Observability.parseTraceparent("garbage"));
        assertEquals("", Observability.parseTraceparent(
                "01-0123456789abcdef0123456789abcdef-0123456789abcdef-01"));
        assertEquals("", Observability.parseTraceparent(
                "00-short-0123456789abcdef-01"));
        assertEquals("", Observability.parseTraceparent(
                "00-0123456789abcdef0123456789abcdef-short-01"));
        assertEquals("", Observability.parseTraceparent(
                "00-0123456789abcdef0123456789abcdef-0123456789abcdef-zz"));
        assertEquals("", Observability.parseTraceparent(
                "00-00000000000000000000000000000000-0123456789abcdef-01"));
        assertEquals("", Observability.parseTraceparent(
                "00-0123456789abcdef0123456789abcdef-0000000000000000-01"));
    }

    @Test
    void newTraceIdIs32HexAndMdcAccessorsWork() {
        String generated = Observability.newTraceId();
        assertTrue(generated.matches("[0-9a-f]{32}"), generated);
        assertEquals("", Observability.traceId());
        MDC.put(Observability.TRACE_ID_KEY, "abc");
        try {
            assertEquals("abc", Observability.traceId());
        } finally {
            MDC.remove(Observability.TRACE_ID_KEY);
        }
    }

    @Test
    void jsonLineLayoutIncludesTraceThreadAndUserFields() {
        ILoggingEvent event = Mockito.mock(ILoggingEvent.class);
        Mockito.when(event.getTimeStamp()).thenReturn(1_700_000_000_000L);
        Mockito.when(event.getLevel()).thenReturn(Level.INFO);
        Mockito.when(event.getLoggerName()).thenReturn("test.logger");
        Mockito.when(event.getMDCPropertyMap()).thenReturn(Map.of(
                Observability.REQUEST_ID_KEY, "r1",
                Observability.TRACE_ID_KEY, "t1",
                Observability.THREAD_ID_KEY, "chat:t1",
                Observability.USER_ID_KEY, "u1"));
        Mockito.when(event.getFormattedMessage()).thenReturn("hello \"world\"\nline2");
        Mockito.when(event.getThrowableProxy()).thenReturn(null);

        String line = new Observability.JsonLineLayout().doLayout(event);
        assertTrue(line.contains("\"request_id\":\"r1\""), line);
        assertTrue(line.contains("\"trace_id\":\"t1\""), line);
        assertTrue(line.contains("\"thread_id\":\"chat:t1\""), line);
        assertTrue(line.contains("\"user_id\":\"u1\""), line);
        assertTrue(line.contains("\"message\":\"hello \\\"world\\\"\\nline2\""), line);
        assertTrue(line.endsWith("}\n"));
    }

    @Test
    void jsonLineLayoutDefaultsMissingMdcToDash() {
        ILoggingEvent event = Mockito.mock(ILoggingEvent.class);
        Mockito.when(event.getTimeStamp()).thenReturn(1_700_000_000_000L);
        Mockito.when(event.getLevel()).thenReturn(Level.WARN);
        Mockito.when(event.getLoggerName()).thenReturn("test.logger");
        Mockito.when(event.getMDCPropertyMap()).thenReturn(Map.of());
        Mockito.when(event.getFormattedMessage()).thenReturn("msg");
        Mockito.when(event.getThrowableProxy()).thenReturn(null);
        String line = new Observability.JsonLineLayout().doLayout(event);
        assertTrue(line.contains("\"trace_id\":\"-\""), line);
        assertTrue(line.contains("\"thread_id\":\"-\""), line);
        assertTrue(line.contains("\"user_id\":\"-\""), line);
    }
}
