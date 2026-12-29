package io.github.paopaonb666.agentbase.extensions;

import ch.qos.logback.classic.Logger;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueForwarder;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueuePublisher;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Observability.setupLogging 的日志外送 appender 挂载/摘除幂等性。 */
class ObservabilityLogQueueTest {

    private static final class NoopPublisher implements LogQueuePublisher {
        @Override public void connect() {}
        @Override public void publish(List<String> messages) {}
        @Override public void keepalive() {}
        @Override public void close() {}
    }

    private static int queueAppenderCount(Logger root) {
        int count = 0;
        java.util.Iterator<ch.qos.logback.core.Appender<ch.qos.logback.classic.spi.ILoggingEvent>> it =
                root.iteratorForAppenders();
        while (it.hasNext()) {
            if (Observability.LOG_QUEUE_HANDLER_NAME.equals(it.next().getName())) {
                count++;
            }
        }
        return count;
    }

    @Test
    void setupLoggingAttachesAndDetachesQueueAppenderIdempotently() {
        Settings.LogQueueSettings s = new Settings().logQueue;
        LogQueueForwarder forwarder = new LogQueueForwarder(s, new NoopPublisher(), false,
                System::nanoTime, null);
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        try {
            Observability.setupLogging(false, forwarder.appender());
            assertEquals(1, queueAppenderCount(root));
            Observability.setupLogging(false, forwarder.appender());
            assertEquals(1, queueAppenderCount(root));

            MDC.put(Observability.REQUEST_ID_KEY, "rid-obs");
            try {
                LoggerFactory.getLogger("agent_base.test").info("hello {}", "world");
            } finally {
                MDC.remove(Observability.REQUEST_ID_KEY);
            }
            assertEquals(1, forwarder.stats().pending());

            Observability.setupLogging(false, null);
            assertEquals(0, queueAppenderCount(root));
        } finally {
            Observability.setupLogging(false, null);
            forwarder.close();
        }
    }
}
