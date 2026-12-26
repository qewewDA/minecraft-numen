package com.dwinovo.numen.api.agent.loop;

import com.dwinovo.numen.api.agent.provider.Usage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ModelPolicyTest {
    private LocalDate today = LocalDate.of(2026, 12, 28);
    private JsonObject saved;

    private ModelPolicy open(String json) {
        return new ModelPolicy(JsonParser.parseString(json).getAsJsonObject(), () -> saved, () -> today, o -> saved = o);
    }

    @Test
    void dailyIncludesConsultsAndSummariesExcludesReadsAndSurvivesReload() {
        String settings = "{\"dailyTokens\":30}";
        var budget = open(settings);
        for (var p : LoopEvent.Purpose.values()) {
            budget.on(new LoopEvent.ModelUsed(new Usage(4, 5, 9999, 1), p));
        }
        assertEquals(30, saved.get("spent").getAsLong());
        assertEquals(Cause.DAILY_LIMIT, budget.check(0, 0).code());
        today = today.minusDays(1);
        var reloaded = open(settings);
        assertEquals(Cause.DAILY_LIMIT, reloaded.check(0, 0).code());
        today = today.plusDays(2);
        assertNull(reloaded.check(0, 0));
        reloaded.on(new LoopEvent.ModelUsed(new Usage(1, 0, 0, 0), LoopEvent.Purpose.TURN));
        assertEquals(1, saved.get("spent").getAsInt());
        assertEquals(today.toString(), saved.get("day").getAsString());
    }

    @Test
    void runAndGoalAreIndependentAndDailyWritesAreOptIn() {
        var budget = open("{\"runTokens\":50,\"goalTokens\":100,\"routineProfile\":\"my:demo\"}");
        assertEquals("my:demo", budget.routineProfile());
        assertNull(budget.check(49, 99));
        assertEquals(Cause.GOAL_LIMIT, budget.check(0, 100).code());
        assertEquals(Cause.RUN_LIMIT, budget.check(50, 0).code());
        budget.on(new LoopEvent.ModelUsed(new Usage(100, 0, 0, 0), LoopEvent.Purpose.TURN));
        assertNull(saved);
        assertNull(open("{}").check(Long.MAX_VALUE, Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, ModelPolicy.addFresh(3, new Usage(Long.MAX_VALUE, 12, 0, 9)));
        assertEquals(3, ModelPolicy.addFresh(3, new Usage(-9, 0, 99, -7)));
    }

    @Test
    void invalidSettingsOrUsageDoNotResetAnEnforcedBudget() {
        for (String json : new String[]{"{\"unknown\":100}", "{\"dailyTokens\":-1}",
                "{\"goalTokens\":0.5}", "{\"runTokens\":\"2\"}", "{\"routineProfile\":true}"}) {
            assertThrows(RuntimeException.class, () -> open(json));
        }
        saved = new JsonObject();
        assertThrows(IllegalArgumentException.class, () -> open("{\"dailyTokens\":10}"));
        assertEquals(Cause.POLICY_ERROR, ModelPolicy.invalid().check(0, 0).code());
    }

    @Test
    void unwritableLedgerBlocksFurtherCalls() {
        var config = new JsonObject();
        config.addProperty("dailyTokens", 50);
        var policy = new ModelPolicy(config, () -> null, () -> today, ignored -> {
            throw new IllegalStateException("write unavailable");
        });
        policy.on(new LoopEvent.ModelUsed(new Usage(1, 0, 0, 0), LoopEvent.Purpose.GOAL));
        assertEquals(Cause.POLICY_ERROR, policy.check(0, 0).code());
    }

    @Test
    void estimatesNeverDebitAndOnlyApplyToActiveBudgets() {
        var policy = open("{\"dailyTokens\":100,\"preflight\":true,\"goalTokens\":20,\"runTokens\":50,\"reserveOutputTokens\":5}");
        policy.on(new LoopEvent.ModelUsed(new Usage(30, 20, 999, 10), LoopEvent.Purpose.TURN));
        assertNull(policy.preflight(10, -1, 35));
        assertEquals(Cause.ESTIMATED_LIMIT, policy.preflight(10, -1, 36).code());
        assertEquals(Cause.ESTIMATED_LIMIT, policy.preflight(20, -1, 26).code());
        assertEquals(Cause.ESTIMATED_LIMIT, policy.preflight(0, 12, 4).code());
        assertNull(policy.preflight(0, 12, 3));
        var snapshot = policy.snapshot(10, 12, "my:main", "my:cheap");
        assertEquals(60, snapshot.dailyUsed());
        assertEquals(3, snapshot.estimatedInputTokens());
        assertEquals(5, snapshot.reserveOutputTokens());
        assertEquals(12, snapshot.goalUsed());
        assertEquals(10, snapshot.runUsed());
        assertEquals("my:cheap", snapshot.lastProfile());
        assertEquals(60, saved.get("spent").getAsLong());
        today = today.plusDays(1);
        var reset = policy.snapshot(0, 0, "", "");
        assertEquals(0, reset.dailyUsed());
        assertTrue(reset.nextResetEpochMillis() > snapshot.nextResetEpochMillis());
    }

    @Test
    void unmeteredSessionDoesNotPersistAndLegacyConfigKeepsWorking() {
        var policy = open("{\"runTokens\":1}");
        assertNull(policy.preflight(0, -1, 1000));
        policy.on(new LoopEvent.ModelUsed(new Usage(1, 2, 50, 3), LoopEvent.Purpose.TURN));
        assertEquals(6, policy.snapshot(0, 0, "", "").dailyUsed());
        assertNull(saved);
        assertThrows(IllegalArgumentException.class, () -> open("{\"preflight\":1}"));
        assertThrows(IllegalArgumentException.class, () -> open("{\"reserveOutputTokens\":-1}"));
        var huge = open("{\"dailyTokens\":9223372036854775807,\"preflight\":true,\"reserveOutputTokens\":1}");
        assertEquals(Cause.ESTIMATED_LIMIT, huge.preflight(0, -1, Long.MAX_VALUE).code());
    }

}
