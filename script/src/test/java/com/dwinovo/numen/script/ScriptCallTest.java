package com.dwinovo.numen.script;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScriptCallTest {

    private static ScriptCall.Host refusingHost() {
        ScriptCatalog.Function dig = new ScriptCatalog.Function(
                1, Set.of(), ScriptCatalog.Kind.VALUE, ScriptType.NOTHING, null);
        ScriptCatalog catalog = new ScriptCatalog(
                Map.of("minecraft.work", Map.of("dig", dig)),
                ScriptCatalog.ModuleSource.NONE,
                Map.of());
        return new ScriptCall.Host() {
            @Override
            public ScriptCatalog catalog() {
                return catalog;
            }

            @Override
            public Invocation invocation(ScriptRun.Call call) {
                throw new ApiError(ErrorKind.BAD_ARGUMENT, "invalid call", null);
            }

            @Override
            public long now() {
                return 0L;
            }
        };
    }

    @Test
    @Timeout(5)
    void refusedCallsDoNotIncrementReceiptCallsButAreIncludedInCalled() {
        ScriptCall call = ScriptCall.inline("""
                local ok, err = pcall(minecraft.work.dig, 1)
                assert(not ok and err.kind == "bad_argument")
                return "done"
                """, refusingHost());

        ScriptCall.Next.Done done = assertInstanceOf(ScriptCall.Next.Done.class, call.begin());
        assertEquals(ScriptCall.Status.OK, done.end().ending().status());
        assertTrue(done.end().receipt().contains("ok · 0 calls ·"), done.end().receipt());

        List<ScriptCall.Called> called = call.drainCalled();
        assertEquals(1, called.size());
        assertEquals("bad_argument", called.get(0).kind());
    }

    @Test
    @Timeout(5)
    void pcallLoopOfRefusedCallsStopsAtCommandLimit() {
        int attempts = ScriptLimits.COMMANDS + 100;
        ScriptCall call = ScriptCall.inline(
                "for i = 1, " + attempts + " do pcall(minecraft.work.dig, i) end",
                refusingHost());

        ScriptCall.Next.Done done = assertInstanceOf(ScriptCall.Next.Done.class, call.begin());
        assertEquals(ScriptCall.Status.STOPPED, done.end().ending().status());
        assertTrue(done.end().receipt().contains(
                "after 0 calls: it reached the limit of " + ScriptLimits.COMMANDS + " calls per run"),
                done.end().receipt());
        assertEquals(ScriptLimits.COMMANDS, call.drainCalled().size());
    }

    @Test
    @Timeout(30)
    void printedCutDoesNotOverflowIntAndSkipsAppendingWhenFull() throws Exception {
        ScriptCall call = ScriptCall.inline("return 1", refusingHost());
        Method print = ScriptCall.class.getDeclaredMethod("print", String.class);
        print.setAccessible(true);
        Field printedField = ScriptCall.class.getDeclaredField("printed");
        printedField.setAccessible(true);
        Field printedCutField = ScriptCall.class.getDeclaredField("printedCut");
        printedCutField.setAccessible(true);

        String fill = "a".repeat(ScriptLimits.PRINTED_CHARS + 10);
        print.invoke(call, fill);
        StringBuilder printed = (StringBuilder) printedField.get(call);
        assertEquals(ScriptLimits.PRINTED_CHARS, printed.length());
        long expectedCut = 11L;
        assertEquals(expectedCut, printedCutField.getLong(call));

        String chunk = "b".repeat(4_000_000);
        int repeats = 540;
        for (int i = 0; i < repeats; i++) {
            print.invoke(call, chunk);
            expectedCut += chunk.length() + 1L;
        }
        assertTrue(expectedCut > Integer.MAX_VALUE);
        assertEquals(ScriptLimits.PRINTED_CHARS, printed.length());
        assertEquals(expectedCut, printedCutField.getLong(call));

        ScriptCall.Next.Done done = assertInstanceOf(ScriptCall.Next.Done.class, call.begin());
        assertTrue(done.end().receipt().contains(
                "[stdout cut at " + ScriptLimits.PRINTED_CHARS + " characters; "
                        + expectedCut + " more were not shown."),
                done.end().receipt());
    }
}
