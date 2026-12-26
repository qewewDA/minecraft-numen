package com.dwinovo.numen.api.client.screen.chat;

import com.dwinovo.numen.api.agent.conversation.Transcript.Entry;
import com.dwinovo.numen.api.agent.llm.ConvoState;
import com.dwinovo.numen.api.agent.llm.ToolOutcome;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.tool.TodoTool;
import com.dwinovo.numen.api.client.chat.OwnerWordsMode;
import com.dwinovo.numen.api.client.chat.RawMessageMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatViewTest {

    private final UUID who = UUID.randomUUID();
    private final OwnerWordsMode owner = new OwnerWordsMode();

    private Entry entry(long ts, ConvoState.Msg msg) {
        return new Entry(ts, who, msg, Long.toString(ts), List.of());
    }

    @Test
    void stableFramesAndPagingReuseReadsButSwitchingModesRevealsTheRawText() {
        String raw = "<query>hello</query>";
        var user = entry(1, new ConvoState.Msg.User(raw));
        var reply = entry(2, new ConvoState.Msg.Assistant(new AssistantTurn("**hey**", List.of(), null, "")));
        var original = List.of(user, reply);
        var history = new ChatView.History().update(original, owner);
        assertSame(history, history.update(original, owner));
        assertEquals("hello", history.users.get(user).quote().body());

        var older = List.of(entry(0, new ConvoState.Msg.User("injected")), user, reply);
        var paged = history.update(older, owner);
        assertNull(paged.users.get(older.get(0)).body());
        assertSame(history.users.get(user), paged.users.get(user));
        assertSame(history.speech.get(reply), paged.speech.get(reply));
        var debug = paged.update(older, new RawMessageMode());
        assertEquals(raw, debug.users.get(user).quote().body());
        assertNotNull(debug.users.get(older.get(0)).body());
    }

    @Test
    void aPlanCanArriveOnAnOlderPageThanItsResult() {
        var call = new LlmToolCall("c", TodoTool.NAME, """
                {"items":["[x] done"]}
                """);
        var assistant = entry(1, new ConvoState.Msg.Assistant(new AssistantTurn("", List.of(call), null, "")));
        var result = entry(2, new ConvoState.Msg.Tool("c", ToolOutcome.success("ok")));
        var history = new ChatView.History().update(List.of(result), owner);
        assertNull(history.results.get("c").plan());
        var paged = history.update(List.of(assistant, result), owner);
        var receipt = paged.results.get("c");
        assertFalse(receipt.failed());
        assertEquals(1, PlanChecklist.done(receipt.plan()));
        assertSame(receipt.plan(), paged.plan(who, 1));
        assertTrue(paged.plan(who, 3).isEmpty());
        assertTrue(paged.plan(UUID.randomUUID(), 1).isEmpty());
        assertTrue(history.plan(who, 1).isEmpty());
        var more = paged.update(List.of(assistant, result, entry(3, new ConvoState.Msg.User("hi"))), owner);
        assertSame(receipt, more.results.get("c"));
    }

    @Test
    void replacingOrClearingTheTimelineCannotLeakAnAnswerForTheSameCallId() {
        var result = entry(1, new ConvoState.Msg.Tool("c", """
                {"answers":[{"question":"where","answer":"home"}]}
                """));
        var first = new ChatView.History().update(List.of(result), owner);
        assertEquals("home", first.results.get("c").answer());
        var replacement = entry(1, new ConvoState.Msg.Tool("c", ToolOutcome.failure("stopped")));
        var next = first.update(List.of(replacement), owner);
        assertTrue(next.results.get("c").failed());
        assertNull(next.results.get("c").answer());
        assertTrue(next.update(List.of(), owner).results.isEmpty());
    }
}
