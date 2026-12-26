package com.dwinovo.lua;

import com.dwinovo.lua.vm.LuaError;
import com.dwinovo.lua.vm.LuaTable;
import com.dwinovo.lua.vm.LuaValue;
import com.dwinovo.lua.vm.lib.StringLib;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuaSandboxHardeningTest {

    private static final LuaSandbox.Limits LIMITS = new LuaSandbox.Limits(
            100_000,
            100_000,
            1_048_576,
            Duration.ofSeconds(5)
    );

    private static LuaSandbox.Outcome run(String name, String code, AtomicReference<LuaSandbox.Outcome> doneRef)
            throws InterruptedException {
        LuaSandbox sandbox = LuaSandbox.builder(LIMITS).build();
        LuaSandbox.Running running = sandbox.start(name, code, List.of(), doneRef::set);
        return running.await();
    }

    @Test
    @Timeout(5)
    void redosPatternTerminatesQuicklyAndCannotBeCaughtByPcall() throws InterruptedException {
        String code = """
                local s = string.rep("a", 30)
                local ok, err = pcall(function()
                    return string.find(s, "a*a*a*a*a*a*a*a*c")
                end)
                return ok
                """;
        long start = System.nanoTime();
        LuaSandbox.Outcome outcome = run("redos", code, new AtomicReference<>());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertFalse(outcome.finished());
        assertEquals(LuaSandbox.Ending.INSTRUCTIONS, outcome.ending());
        assertNotNull(outcome.message());
        assertTrue(outcome.message().contains("step limit"), outcome.message());
        assertTrue(elapsedMs < 2_000L, "ReDoS pattern took too long: " + elapsedMs + "ms");
    }

    @Test
    @Timeout(5)
    void patternMatchStopsWhenThreadInterrupted() {
        LuaValue find = new StringLib().call(LuaValue.valueOf("string"), new LuaTable()).get("find");
        LuaValue subject = LuaValue.valueOf("a".repeat(50));
        LuaValue pattern = LuaValue.valueOf("a*a*a*c");

        Thread.currentThread().interrupt();
        try {
            StringLib.MatchLimitError err = assertThrows(
                    StringLib.MatchLimitError.class,
                    () -> find.call(subject, pattern)
            );
            assertTrue(err.isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @Timeout(5)
    void toJavaRejectsBinaryDagBomb() {
        LuaTable node = new LuaTable();
        for (int i = 0; i < 30; i++) {
            LuaTable parent = new LuaTable();
            parent.rawset(1, node);
            parent.rawset(2, node);
            node = parent;
        }
        LuaTable root = node;

        LuaError err = assertThrows(LuaError.class, () -> LuaSandbox.toJava(root));
        assertTrue(err.getMessage().contains("node limit"), err.getMessage());
    }

    @Test
    @Timeout(5)
    void errorValueSharesNodeBudgetAcrossKeys() throws InterruptedException {
        String code = """
                local function dag(depth)
                    local n = {}
                    for i = 1, depth do
                        n = { n, n }
                    end
                    return n
                end
                error({ a = dag(14), b = dag(14), c = dag(14) })
                """;
        LuaSandbox.Outcome outcome = run("error_dag_budget", code, new AtomicReference<>());
        assertFalse(outcome.finished());
        assertEquals(LuaSandbox.Ending.ERROR, outcome.ending());
        assertNotNull(outcome.message());
        assertTrue(outcome.message().contains("node limit"), outcome.message());
    }

    @Test
    void toJavaAllowsSharedSmallTable() {
        LuaTable shared = new LuaTable();
        shared.rawset("x", LuaValue.valueOf(42));
        LuaTable outer = new LuaTable();
        outer.rawset("a", shared);
        outer.rawset("b", shared);

        Object result = LuaSandbox.toJava(outer);
        Map<?, ?> map = assertInstanceOf(Map.class, result);
        assertEquals(Map.of("x", 42L), map.get("a"));
        assertEquals(Map.of("x", 42L), map.get("b"));
    }

    @Test
    void toJavaRejectsCyclicTable() {
        LuaTable cyclic = new LuaTable();
        cyclic.rawset("self", cyclic);

        LuaError err = assertThrows(LuaError.class, () -> LuaSandbox.toJava(cyclic));
        assertTrue(err.getMessage().contains("cyclic"), err.getMessage());
    }

    @Test
    void toJavaRejectsDeeplyNestedTable() {
        LuaTable cur = new LuaTable();
        for (int i = 0; i < 70; i++) {
            LuaTable parent = new LuaTable();
            parent.rawset(1, cur);
            cur = parent;
        }
        LuaTable deep = cur;

        LuaError err = assertThrows(LuaError.class, () -> LuaSandbox.toJava(deep));
        assertTrue(err.getMessage().contains("deep"), err.getMessage());
    }

    @Test
    @Timeout(5)
    void deepCompileStackOverflowDoesNotDeadlock() throws InterruptedException {
        String code = "return " + "(".repeat(20_000) + "1" + ")".repeat(20_000);
        AtomicReference<LuaSandbox.Outcome> doneRef = new AtomicReference<>();

        LuaSandbox.Outcome outcome = run("deep", code, doneRef);

        assertFalse(outcome.finished());
        assertTrue(outcome.ending() == LuaSandbox.Ending.STACK || outcome.ending() == LuaSandbox.Ending.UNREADABLE,
                "unexpected ending: " + outcome.ending());
        assertSame(outcome, doneRef.get());
    }

    @Test
    @Timeout(5)
    void stringByteRejectsSliceOverMaxExpandValues() throws InterruptedException {
        int over = LuaTable.MAX_EXPAND_VALUES + 1;
        String code = "local s = string.rep('a', " + over + "); return string.byte(s, 1, " + over + ")";

        LuaSandbox.Outcome outcome = run("byte_limit", code, new AtomicReference<>());

        assertFalse(outcome.finished());
        assertEquals(LuaSandbox.Ending.ERROR, outcome.ending());
        assertNotNull(outcome.message());
        assertTrue(outcome.message().contains("string.byte slice too long"), outcome.message());
    }

    @Test
    @Timeout(5)
    void tableUnpackRejectsRangeOverMaxExpandValuesAndOverflow() throws InterruptedException {
        LuaTable empty = new LuaTable();
        assertEquals(LuaTable.MAX_EXPAND_VALUES, empty.unpack(1, LuaTable.MAX_EXPAND_VALUES).narg());

        LuaError direct = assertThrows(LuaError.class, () -> empty.unpack(1, LuaTable.MAX_EXPAND_VALUES + 1));
        assertTrue(direct.getMessage().contains("too many results to unpack"), direct.getMessage());

        String overflowCode = "return table.unpack({}, -2147483648, 2147483647)";
        LuaSandbox.Outcome outcome = run("unpack_overflow", overflowCode, new AtomicReference<>());
        assertFalse(outcome.finished());
        assertEquals(LuaSandbox.Ending.ERROR, outcome.ending());
        assertNotNull(outcome.message());
        assertTrue(outcome.message().contains("too many results to unpack"), outcome.message());
    }
}
