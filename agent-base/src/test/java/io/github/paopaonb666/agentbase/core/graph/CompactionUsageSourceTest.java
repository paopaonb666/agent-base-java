package io.github.paopaonb666.agentbase.core.graph;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.llm.UsageContext;
import io.github.paopaonb666.agentbase.core.text.EstimatingTokenCounter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W5：CompactionService 异步摘要任务显式绑定 UsageContext source=compaction。 */
class CompactionUsageSourceTest {

    @AfterEach
    void restore() {
        ContextEngine.setTokenCounter(null);
    }

    @Test
    void compactionSummarizerSeesCompactionUsageAttribution() throws Exception {
        ContextEngine.setTokenCounter(EstimatingTokenCounter.INSTANCE);
        Settings.MemorySettings memory = new Settings.MemorySettings();
        memory.compactionRatio = 0.7;
        memory.compactionKeepRecentTurns = 1;
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            messages.add(UserMessage.from("用户消息" + i + " " + "长文本".repeat(20)));
            messages.add(AiMessage.from("助手回复" + i + " " + "长文本".repeat(20)));
        }
        cp.put("chat:t1", new GraphState(messages, Map.of()));
        AtomicReference<UsageContext.Attribution> seen = new AtomicReference<>();
        CountDownLatch summarized = new CountDownLatch(1);
        CompactionService.Summarizer summarizer = (transcript, targetChars) -> {
            seen.set(UsageContext.current());
            summarized.countDown();
            return "摘要内容";
        };
        CompactionService service = new CompactionService(cp, memory, 100, summarizer);
        try {
            service.onRunTerminated(RunConfig.of("chat:t1", "u1"), null);
            assertTrue(summarized.await(3, TimeUnit.SECONDS), "压缩摘要应被触发");
            UsageContext.Attribution attr = seen.get();
            assertNotNull(attr, "摘要通道应运行在 UsageContext 内");
            assertEquals("compaction", attr.source());
            assertEquals("u1", attr.userId());
            assertEquals("chat", attr.module());
            assertEquals("chat:t1", attr.threadId());
            assertEquals(null, attr.runId());
            assertEquals(null, attr.runSink());
            assertTrue(attr.attempt() == 0);
        } finally {
            service.close();
        }
    }
}
