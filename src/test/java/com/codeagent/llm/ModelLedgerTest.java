package com.codeagent.llm;

import com.codeagent.config.AppProps;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 跨会话模型成本台账：追加、按模型/类型均值、窗口外样本剔除、禁用时不写不读。 */
class ModelLedgerTest {

    @TempDir
    Path temp;

    private AppProps props() {
        AppProps p = new AppProps();
        p.setHome(temp.toString());
        p.setModelLedgerEnabled(true);
        p.setModelLedgerWindowDays(30);
        p.setModelLedgerMaxSamples(50);
        return p;
    }

    @Test
    void recordsAndAveragesCostPerModelAndKind() {
        ModelLedger ledger = new ModelLedger(props());

        ledger.record("m-a", "turn", new BigDecimal("0.2"), 1000, 100, 800, 200);
        ledger.record("m-a", "turn", new BigDecimal("0.4"), 2000, 200, 1000, 1000);
        ledger.record("m-a", "compaction", new BigDecimal("0.1"), 500, 50, 0, 500);
        ledger.record("m-b", "turn", new BigDecimal("0.9"), 1000, 100, 0, 1000);

        assertTrue(Files.exists(ledger.file()));
        assertEquals(0, new BigDecimal("0.3").compareTo(ledger.avgCostPerCall("m-a", "turn")));
        assertEquals(0, new BigDecimal("0.1").compareTo(ledger.avgCostPerCall("m-a", "compaction")));
        assertEquals(0, new BigDecimal("0.9").compareTo(ledger.avgCostPerCall("m-b", "turn")));
        assertNull(ledger.avgCostPerCall("m-c", "turn"), "无样本返回 null");
    }

    @Test
    void skipsOldEntriesOutsideWindow() throws Exception {
        ModelLedger ledger = new ModelLedger(props());
        ledger.record("m-a", "turn", new BigDecimal("0.5"), 1000, 100, 0, 1000);
        Files.writeString(ledger.file(),
                "{\"ts\":\"2020-01-01T00:00:00Z\",\"model\":\"m-a\",\"kind\":\"turn\",\"cost_cny\":99.0}\n",
                StandardOpenOption.APPEND);

        assertEquals(0, new BigDecimal("0.5").compareTo(ledger.avgCostPerCall("m-a", "turn")), "30 天窗口外的老样本不参与均值");
    }

    @Test
    void disabledLedgerNeitherWritesNorReadsAndCanReset() {
        AppProps p = props();
        p.setModelLedgerEnabled(false);
        ModelLedger disabled = new ModelLedger(p);
        disabled.record("m-a", "turn", new BigDecimal("0.5"), 1000, 100, 0, 1000);
        assertFalse(Files.exists(disabled.file()));
        assertNull(disabled.avgCostPerCall("m-a", "turn"));
        assertFalse(disabled.enabled());

        ModelLedger enabled = new ModelLedger(props());
        enabled.record("m-a", "turn", new BigDecimal("0.5"), 1000, 100, 0, 1000);
        assertNotNull(enabled.avgCostPerCall("m-a", "turn"));
        enabled.reset();
        assertFalse(Files.exists(enabled.file()));
    }
}
