package com.dwinovo.numen.api.agent.llm;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConvoSnapshotTest {
    @Test
    void sharedSnapshotSurvivesAppendReloadReplacementAndClear() {
        var state = new ConvoState(ConvoState.Journal.NONE);
        var old = state.snapshot();
        state.preload(List.of(new ConvoState.Msg.User("first")));
        assertTrue(old.isEmpty());
        var one = state.snapshot();
        assertSame(one, state.snapshot());
        assertThrows(UnsupportedOperationException.class, one::clear);
        state.addMeta("next");
        assertEquals(1, one.size());
        assertEquals(2, state.snapshot().size());
        state.replaceAll(List.of(new ConvoState.Msg.User("replacement")));
        assertEquals("replacement", ((ConvoState.Msg.User) state.snapshot().get(0)).content());
        state.replaceAll(List.of());
        assertTrue(state.snapshot().isEmpty());
        assertEquals("first", ((ConvoState.Msg.User) one.get(0)).content());
    }
}
