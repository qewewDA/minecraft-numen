package com.dwinovo.numen.api.agent.loop;

import com.dwinovo.numen.api.agent.http.CancelToken;
import com.dwinovo.numen.api.agent.inbox.EventTypes;
import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.Usage;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ModelGuardTest extends LoopHarness {
    @Test
    void blockedStartLeavesOwnerInputPending() {
        model.spending = used -> Cause.of(Cause.DAILY_LIMIT);
        ownerSays("wait for tomorrow");
        loop.tick();
        assertEquals(Hold.BLOCKED, loop.hold());
        assertEquals(1, inbox.count(EventTypes.QUERY));
        assertTrue(model.calls.isEmpty());
        assertTrue(consumedSeqs.isEmpty());
        assertEquals(1, eventsOf(LoopEvent.HoldChanged.class).size());
        model.spending = used -> null;
        ownerSays("continue");
        assertEquals(1, model.calls.size());
        assertTrue(model.last().lastUser().contains("wait for tomorrow"));
    }

    @Test
    void capAfterToolResultStopsBeforeAnotherTurn() {
        model.spending = used -> used >= 12 ? Cause.of(Cause.RUN_LIMIT) : null;
        ownerSays("work");
        model.last().onDone().accept(new ModelOutcome.Answered(
                new AssistantTurn("", List.of(tool("a")), null), new Usage(5, 4, 100, 3)));
        tools.finish("a");
        assertEquals(1, model.calls.size());
        assertEquals(Cause.RUN_LIMIT, eventsOf(LoopEvent.TurnFailed.class).get(0).cause().code());
        assertNull(loop.phase());
    }

    @Test
    void summaryAndJudgeRespectTheGate() {
        model.spending = used -> used >= 5 ? Cause.of(Cause.RUN_LIMIT) : null;
        memory.due = true;
        ModelRequest request = memory.compactRequests.get(0);
        memory.compactRequests = List.of(request, request);
        ownerSays("new input");
        model.last().onDone().accept(new ModelOutcome.Answered(
                new AssistantTurn("partial", List.of(), null), new Usage(5, 0, 0, 0)));
        assertEquals(1, memory.failures.size());
        assertEquals(0, memory.applied);
        assertEquals(1, model.calls.size());
        assertEquals(1, inbox.count(EventTypes.QUERY));
        model.spending = used -> Cause.of(Cause.GOAL_LIMIT);
        var results = new java.util.ArrayList<ModelOutcome>();
        loop.consult(LoopEvent.Purpose.GOAL, request, new CancelToken(), results::add);
        assertEquals(Cause.GOAL_LIMIT, ((ModelOutcome.Failed) results.get(0)).cause().code());
        assertEquals(1, model.calls.size());
    }

    @Test
    void twoFailuresWarnAndThreeIdenticalFailuresStop() {
        ownerSays("mine");
        for (int i = 1; i <= 3; i++) {
            model.last().callTools(tool("id" + i));
            tools.finish(tools.sink, "id" + i, ToolOutcome.failure("no pickaxe"));
            if (i == 2) assertTrue(model.last().lastUser().contains("failed twice"));
        }
        assertEquals(3, model.calls.size());
        assertNull(loop.phase());
        assertEquals(Cause.REPEATED_ACTION, eventsOf(LoopEvent.TurnFailed.class).get(0).cause().code());
        ownerSays("I have supplied a pickaxe");
        assertEquals(4, model.calls.size());
    }

    @Test
    void successfulWorkAndChangedArgumentsBreakTheStreak() {
        Run run = new Run(1, false, false, false);
        run.result(tool("a"), true);
        run.result(tool("b"), true);
        assertEquals(2, run.streak);
        run.result(new com.dwinovo.numen.api.agent.provider.LlmToolCall("c", "mine", "{\"x\":3}"), true);
        assertEquals(1, run.streak);
        run.result(tool("d"), false);
        assertEquals(0, run.streak);
    }

    @Test
    void preflightStopsTheActualRequestWithoutRetryOrUsage() {
        model.estimate = request -> Cause.of(Cause.ESTIMATED_LIMIT);
        ownerSays("measure");
        assertEquals(1, model.turnRequests);
        assertTrue(model.calls.isEmpty());
        assertEquals(Hold.FAILED, loop.hold());
        assertEquals(0, loop.runTokens());
        assertEquals(Cause.ESTIMATED_LIMIT, eventsOf(LoopEvent.TurnFailed.class).get(0).cause().code());
        assertTrue(eventsOf(LoopEvent.ModelUsed.class).isEmpty());
        var results = new java.util.ArrayList<ModelOutcome>();
        loop.consult(LoopEvent.Purpose.GOAL, memory.compactRequests.get(0), new CancelToken(), results::add);
        assertEquals(Cause.ESTIMATED_LIMIT, ((ModelOutcome.Failed) results.get(0)).cause().code());
        assertTrue(model.calls.isEmpty());
    }

    @Test
    void preflightAlsoAppliesToCompaction() {
        memory.due = true;
        model.estimate = request -> Cause.of(Cause.ESTIMATED_LIMIT);
        ownerSays("work");
        assertEquals(1, memory.failures.size());
        assertEquals(0, memory.applied);
        assertTrue(model.calls.isEmpty());
    }

}
