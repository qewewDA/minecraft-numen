package com.dwinovo.numen.api.task;

import com.dwinovo.numen.api.db.Engine;
import com.dwinovo.numen.api.records.TimerBook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DailyRoutineTest {
    private static final UUID HER = new UUID(1, 23);
    private static final DailyRoutine.Scene SUN = new DailyRoutine.Scene(true, 11999, false, false);
    private static final DailyRoutine.Scene RAIN = new DailyRoutine.Scene(true, 12000, true, false);
    private static final DailyRoutine.Scene RISK = new DailyRoutine.Scene(true, 100, false, true);
    private static final DailyRoutine.Scene FIXED = new DailyRoutine.Scene(false, 100, false, false);

    @Test
    void cooperatingToolsBindUsingTheirLuaNames() {
        com.dwinovo.numen.api.sdk.SdkFixture.ready();
        for (String fn : List.of("crew", "duties", "claim_duty", "release_duty")) {
            assertNotNull(com.dwinovo.numen.api.sdk.ApiRegistry.function("numen." + fn), fn);
        }
    }

    @Test
    void timeWeatherAndDangerAreCombinedWithWorldTimeBoundaries() {
        var rule = DailyRoutine.parse("[idle:day,clear,miner] 只看矿洞入口");
        assertNotNull(rule);
        assertTrue(rule.matches(SUN));
        assertFalse(rule.matches(RAIN));
        assertFalse(rule.matches(RISK));
        assertFalse(rule.matches(FIXED));
        assertFalse(rule.matches(null));
        assertTrue(rule.matches(new DailyRoutine.Scene(true, 24000, false, false)));
        assertFalse(rule.matches(new DailyRoutine.Scene(true, 0, true, false)));
        assertTrue(DailyRoutine.parse("[idle:rain,night] hi").matches(RAIN));
        assertTrue(DailyRoutine.parse("[idle:porter] hi").matches(FIXED));
        assertFalse(DailyRoutine.parse("[idle:porter] hi").matches(RISK));
        assertFalse(DailyRoutine.parse("[idle:clear] hi").matches(FIXED));
    }

    @Test
    void onlyTheOwnersMarkerDefinesShiftsAndDistinctRoles() {
        var shifts = List.of("[idle:day,miner] night", "[idle:night,guard] day", "[idle:miner] day",
                "[idle] guard", "[idle:day] builder", "please [idle:builder] help").stream()
                .map(text -> new Schedule("id", text, 1000, 1000)).toList();
        assertEquals(List.of("guard", "miner"), DailyRoutine.roles(shifts, null, false));
        assertEquals(List.of("miner"), DailyRoutine.roles(shifts, SUN, true));
        assertEquals(List.of("guard", "miner"), DailyRoutine.roles(shifts, RAIN, true));
        assertEquals(List.of(), DailyRoutine.roles(shifts, RISK, true));
        assertTrue(shifts.get(3).idleOnly());
        assertFalse(shifts.get(5).idleOnly());
    }

    @Test
    void malformedConditionsNeverFallBackToUnconditionalSpeech() {
        for (var text : List.of("[idle:day,night] go", "[idle:miner,builder] go", "[idle:] go",
                "[idle:day,] go", "[idle:rain]  ", "[idle:clear,rain] go", "[idle:unknown] go",
                "[idle:day]go", "[idle:day,day] go", "[idle:")) {
            assertNull(DailyRoutine.parse(text), text);
            assertTrue(new Schedule("id", text, 1000, 1000).idleOnly(), text);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void dangerBusyAndOffShiftAreSkippedWithoutReplayAfterReopening(Engine engine, @TempDir Path dir) throws Exception {
        try (var f = new TimersFixture(engine, dir)) {
            var timers = f.timers();
            assertThrows(IllegalArgumentException.class,
                    () -> timers.putSchedule(HER, null, "[idle:day,night] go", 1000, 0));
            var saved = timers.putSchedule(HER, null, "[idle:day,clear,farmer] inspect only", 1000, 0);
            timers.duties.claim(HER, HER, "home", "a", 10);
            f.settle();
            f.reopen();
            assertEquals(List.of(saved), f.timers().schedules(HER));
            assertEquals(List.of(), f.timers().duties.active(HER, "home", 20));
            class Probe implements Timers.Hands {
                final List<String> said = new ArrayList<>();
                boolean idle;
                DailyRoutine.Scene scene;
                public boolean seated(UUID id) { return true; }
                public boolean idle(UUID id) { return idle; }
                public boolean remind(UUID id, TimerBook.Timer t) { return false; }
                public DailyRoutine.Scene scene(UUID id) { return scene; }
                public void say(UUID id, Schedule s) { said.add(s.words()); }
            }
            var probe = new Probe();
            probe.scene = SUN;
            f.timers().sweep(1000, probe);
            probe.idle = true;
            probe.scene = RISK;
            f.timers().sweep(2000, probe);
            probe.scene = RAIN;
            f.timers().sweep(3000, probe);
            probe.scene = SUN;
            f.timers().sweep(3020, probe);
            assertTrue(probe.said.isEmpty());
            f.timers().sweep(4000, probe);
            assertEquals(List.of(saved.words()), probe.said);
            assertTrue(f.timers().deleteSchedule(HER, saved.id()));
            f.timers().sweep(5000, probe);
            assertEquals(1, probe.said.size());
        }
    }
}
