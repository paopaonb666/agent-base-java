package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** UsageLedger：空值忽略、上限丢最旧、token 求和与 clear 语义。 */
class UsageLedgerTest {

    private static UsageRecordDraft draft(int prompt, int completion) {
        return UsageRecordDraft.run("r", "u", "chat", "t", "main", "m", prompt, completion, 1, true, 0, null);
    }

    @Test
    void recordsSumsTokensAndDropsOldestOverCapacity() {
        UsageLedger ledger = new UsageLedger();
        ledger.record(null);
        assertEquals(0, ledger.size());
        assertEquals(0, ledger.sumPromptTokens());
        assertEquals(0, ledger.sumCompletionTokens());
        ledger.record(draft(3, 5));
        ledger.record(draft(7, 11));
        assertEquals(2, ledger.size());
        assertEquals(2, ledger.count());
        assertEquals(10, ledger.sumPromptTokens());
        assertEquals(16, ledger.sumCompletionTokens());
        assertEquals(2, ledger.copy().size());
        ledger.clear();
        assertTrue(ledger.snapshot().isEmpty());

        for (int i = 0; i < UsageLedger.CAPACITY + 3; i++) {
            ledger.record(draft(1, 1));
        }
        assertEquals(UsageLedger.CAPACITY, ledger.size());
        assertEquals(3, ledger.dropped());
    }
}
